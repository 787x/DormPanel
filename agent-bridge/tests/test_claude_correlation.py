import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from dormpanel_agent.adapters import Claude
from dormpanel_agent.cli import main
from dormpanel_agent.hooks import observation
from dormpanel_agent.store import Store


class ClaudeCorrelationTest(unittest.TestCase):
    def test_native_references_cross_long_transcript_and_do_not_reassign_old_tools(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / "session.jsonl"
            store = Store(root / "bridge.db")
            adapter = Claude(root)
            try:
                def append(uuid, category, **fields):
                    with log.open("ab") as stream:
                        stream.write(json.dumps({"uuid": uuid, "type": category, "sessionId": "session",
                                                 "timestamp": "2026-12-01T00:00:00Z", **fields}).encode() + b"\n")

                def hook(event, prompt=None, call=None, **fields):
                    projected = observation({"hook_event_name": event, "session_id": "session",
                                             "prompt_id": prompt, "tool_use_id": call, **fields})
                    if projected is not None:
                        with store.tx() as db:
                            store.claude_hook(db, projected, False)
                    return projected

                self.assertIsNone(hook("Notification", notification_type="idle_prompt"))
                hook("PreToolUse", "prompt1", "tool1", tool_name="Edit")
                hook("PermissionRequest", "prompt1", "tool1", tool_name="Edit")
                self.assertEqual(store.page({}, 50, None), [])
                append("u1", "user", promptId="prompt1", message={"content": "private"})
                adapter.scan(store, lambda: None)
                append("a1", "assistant", parentUuid="u1", message={"content": [
                    {"type": "tool_use", "id": "tool1", "name": "Edit", "input": {"file_path": "/private/test.py"}},
                ]})
                for index in range(20):
                    append(f"large-{index}", "unknown", unrelated="x" * 12_000)
                append("u2", "user", promptId="prompt2", message={"content": "second"})
                for _ in range(3):
                    adapter.scan(store, lambda: None)
                old = next(row for row in store.page({}, 50, None) if row["turnId"] == "u1")
                self.assertEqual(old["toolCalls"], 1)
                self.assertEqual(len(old["files"]), 1)
                self.assertEqual(old["requests"][0]["requestId"], "tool1")
                hook("PermissionRequest", "prompt1", "tool1")
                hook("PermissionDenied", "prompt1", "tool1")
                hook("PostToolUseFailure", "prompt1", "tool1", tool_response="private tool output")
                hook("Notification", "prompt2", notification_type="idle_prompt")
                hook("Stop", "prompt1", last_assistant_message="private reply")
                hook("SessionEnd")
                tasks = {row["turnId"]: row for row in store.page({}, 50, None)}
                self.assertEqual(tasks["u1"]["state"], "COMPLETED")
                self.assertEqual(tasks["u1"]["requests"], [])
                self.assertEqual(tasks["u2"]["wait"], "INPUT")
                self.assertNotIn("private", json.dumps(tasks))
                with store.tx(False) as db:
                    self.assertEqual(json.loads(db.execute("SELECT body FROM sessions").fetchone()[0])["state"], "ended")
                hook("StopFailure", "prompt2")
                self.assertEqual(next(row for row in store.page({}, 50, None)
                                      if row["turnId"] == "u2")["state"], "FAILED")
            finally:
                adapter.close()

    def test_permission_denial_before_request_does_not_reopen_on_replay(self):
        with tempfile.TemporaryDirectory() as directory:
            store = Store(Path(directory) / "bridge.db")
            from dormpanel_agent.protocol import clock
            def hook(name, prompt, call):
                return observation({"hook_event_name": name, "session_id": "claude", "prompt_id": prompt,
                                    "tool_use_id": call, "tool_name": "Read"})
            with store.tx() as db:
                for turn in ("one", "two"):
                    store.ingest(db, {"version": 1, "id": turn, "type": "task.started", "sessionId": "claude",
                                      "turnId": turn, "time": clock(), "order": 1}, "claude", "claude")
                    store.claude_link(db, "claude", "prompt:" + turn, turn)
                store.claude_link(db, "claude", "call:A", "one")
                store.claude_hook(db, hook("PermissionDenied", "one", "A"), False)
                store.claude_hook(db, hook("PermissionRequest", "two", "B"), False)
                store.claude_hook(db, hook("PermissionRequest", "two", "A"), False)  # conflicting native IDs
                store.claude_hook(db, hook("PermissionRequest", "one", "A"), False)
            store.restart()
            with store.tx() as db:
                store.claude_hook(db, hook("PermissionRequest", "one", "A"), False)
            tasks = {row["turnId"]: row for row in store.page({}, 10, None)}
            self.assertEqual(tasks["one"]["requests"], [])
            self.assertEqual([r["requestId"] for r in tasks["two"]["requests"]], ["B"])
            self.assertEqual([a["requestId"] for a in store.snapshot("")["alerts"]], ["B"])

    def test_cli_hook_network_failure_returns_success_without_details(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = {"lan": None, "port": 8765, "demo": False, "days": 30, "diskMiB": 128,
                      "scanSeconds": 3, "adapters": {"claude": directory}}
            (root / "config.json").write_text(json.dumps(config))
            payload = b'{"hook_event_name":"SessionStart","session_id":"session"}'
            with patch("sys.argv", ["dormpanel-agent", "--home", directory, "claude-event"]), \
                 patch("sys.stdin", SimpleNamespace(buffer=io.BytesIO(payload))), \
                 patch("sys.stderr", new_callable=io.StringIO) as stderr, \
                 patch("dormpanel_agent.cli.connectivity", return_value={}), \
                 patch("dormpanel_agent.cli.send", side_effect=OSError("secret")):
                self.assertEqual(main(), 0)
                self.assertEqual(stderr.getvalue(), "")
