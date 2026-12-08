import json
import os
from datetime import datetime
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

from dormpanel_agent.adapters import Claude, Codex
from dormpanel_agent.store import DAY, Store, statistics


class ObservationReviewTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.now = 1796083200000
        for module in ("store", "protocol", "adapters"):
            mock = patch(f"dormpanel_agent.{module}.clock", side_effect=lambda: self.now)
            mock.start()
            self.addCleanup(mock.stop)
        self.store = Store(self.root / "bridge.db")

    def record(self, kind, turn, order, **data):
        raw = {"version": 1, "id": f"{turn}:{kind}:{order}", "type": kind, "sessionId": "session",
               "turnId": turn, "order": order, "time": self.now, "data": data}
        with self.store.tx() as db:
            return self.store.ingest(db, raw, "custom", "review")

    def recent(self):
        return {row["turnId"]: row for row in self.store.snapshot("")["tasks"]}

    def test_long_tool_and_both_wait_types_age_without_losing_display(self):
        for turn in ("build", "input", "permission"):
            self.record("task.started", turn, 1)
        self.record("tool.started", "build", 2, tool="Bash", callId="build-tool")
        self.record("task.updated", "input", 2, state="WAITING_USER", callId="input-tool")
        self.record("approval.requested", "permission", 2, callId="approval")
        original = self.store.snapshot("")["alerts"]
        self.now += 10 * 60_000
        self.store.sweep_activity()
        self.assertEqual({row["observation"] for row in self.recent().values()}, {"STALE"})
        self.assertEqual({k: row["state"] for k, row in self.recent().items()},
                         {"build": "WORKING", "input": "WAITING_USER", "permission": "WAITING_USER"})
        self.assertEqual({row["wait"] for row in self.recent().values()}, {None, "INPUT", "PERMISSION"})
        self.store.restart()
        self.assertEqual({row["observation"] for row in self.recent().values()}, {"STALE"})
        self.record("task.updated", "build", 3, state="WORKING")
        self.assertEqual(self.recent()["build"]["observation"], "ACTIVE")
        self.record("approval.requested", "permission", 3, callId="approval")
        self.assertEqual(self.store.snapshot("")["alerts"], original)
        self.record("task.completed", "permission", 4)
        self.assertNotIn("permission", self.recent())
        self.assertEqual(next(t for t in self.store.page({}, 10, None) if t["turnId"] == "permission")["state"],
                         "COMPLETED")
        self.now += DAY + 1
        self.store.sweep_activity()
        self.assertEqual(set(self.recent()), {"input"})

    def test_stale_wait_has_priority_but_recent_capacity_is_bounded(self):
        with patch("dormpanel_agent.store.MAX_ACTIVE", 4):
            for turn in ("wait", "historical", "one", "two"):
                self.record("task.started", turn, 1)
            self.record("approval.requested", "wait", 2, callId="key")
            self.now += 600_000
            self.store.sweep_activity()
            self.record("task.started", "new", 1)
            self.assertIn("wait", self.recent())
            self.assertIn("new", self.recent())
            self.assertEqual(len(self.recent()), 4)
            self.assertEqual(self.store.diagnostics()["counts"]["activeEvicted"], 1)

    def test_covering_one_gap_does_not_hide_another_across_restart(self):
        with patch("dormpanel_agent.store.MAX_ALERTS", 2):
            self.record("task.started", "turn", 1)
            for order, call in enumerate("ABCD", 2):
                self.record("approval.requested", "turn", order, callId=call)
            full = self.store.snapshot("")
            self.assertTrue(full["alertCapacityPressure"])
            self.assertEqual(full["alertCoverageGaps"], 2)
            self.record("approval.resolved", "turn", 6, callId="A")
            self.assertFalse(self.store.snapshot("")["alertCapacityPressure"])
            self.record("approval.requested", "turn", 7, callId="E")
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 2)
            self.store.restart()
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 2)
            self.record("approval.resolved", "turn", 8, callId="C")
            self.record("approval.resolved", "turn", 9, callId="D")
            final = self.store.snapshot("")
            self.assertFalse(final["alertsOverflow"])
            self.assertGreaterEqual(self.store.diagnostics()["counts"]["alertsDropped"], 2)

    def test_resolution_receipt_precedes_request_and_is_scoped_to_turn(self):
        self.record("approval.resolved", "turn", 3, callId="A")
        self.record("approval.requested", "turn", 2, callId="A")
        self.record("task.started", "turn", 1)
        self.assertEqual(self.recent()["turn"]["requests"], [])
        self.assertEqual(self.store.snapshot("")["alerts"], [])
        self.store.restart()
        self.record("approval.requested", "turn", 4, callId="A")
        self.assertEqual(self.recent()["turn"]["requests"], [])
        self.record("task.started", "other", 1)
        self.record("approval.requested", "other", 2, callId="A")
        self.assertEqual(self.recent()["other"]["requests"][0]["requestId"], "A")
        self.assertEqual(len(self.store.snapshot("")["alerts"]), 1)

    def codex_row(self, category, **payload):
        return json.dumps({"type": category, "timestamp": self.now, "payload": payload}).encode() + b"\n"

    def test_late_first_seen_counter_unknown_and_reset_freezes_known_usage(self):
        base = self.root / "codex"
        base.mkdir()
        adapter = Codex(base)
        self.addCleanup(adapter.close)
        log = base / "rollout-fragment.jsonl"
        enc = self.codex_row
        def count(turn, total, last):
            return enc("event_msg", type="token_count", turn_id=turn, info={
                "total_token_usage": {"total_tokens": total}, "last_token_usage": {"total_tokens": last}})
        log.write_bytes(enc("session_meta", id="fragment") + enc("event_msg", type="task_started", turn_id="later") +
                        count("later", 12_000, 2_000) + enc("event_msg", type="task_complete", turn_id="later"))
        adapter.scan(self.store, lambda: None)
        self.assertIsNone(self.store.page({}, 20, None)[0]["tokens"])
        other = base / "rollout-complete.jsonl"
        other.write_bytes(enc("session_meta", id="complete") + enc("event_msg", type="task_started", turn_id="first")
                          + count("first", 10, 10) + enc("event_msg", type="task_complete", turn_id="first")
                          + enc("event_msg", type="task_started", turn_id="second")
                          + count("second", 17, 7) + count("second", 4, 4) + count("second", 25, 21))
        for _ in range(2):
            adapter.scan(self.store, lambda: None)
        rows = {r["turnId"]: r["tokens"] for r in self.store.page({}, 20, None)}
        self.assertEqual(rows, {"later": None, "first": 10, "second": 7})
        with self.store.tx(False) as db:
            total = statistics(db, 0, self.now + 1)["total"]
        self.assertEqual(total["tokenSamples"], 2)
        self.assertEqual(total["partialTokenSamples"], 1)
        self.assertEqual(total["tokens"], 17)

    def test_explicit_continuation_without_start_and_ambiguous_fragment(self):
        base = self.root / "codex"
        base.mkdir()
        adapter = Codex(base)
        self.addCleanup(adapter.close)
        session = str(uuid4())
        original = base / f"rollout-previous-{session}.jsonl"
        enc = self.codex_row
        original.write_bytes(enc("session_meta", id=session) + enc("event_msg", type="task_started", turn_id="turn")
                             + enc("event_msg", type="token_count", turn_id="turn", info={
                                 "total_token_usage": {"total_tokens": 8}, "last_token_usage": {"total_tokens": 8},
                             }))
        adapter.scan(self.store, lambda: None)
        fragment = base / f"rollout-continuation-{session}.jsonl"
        fragment.write_bytes(enc("response_item", type="function_call", turn_id="turn", call_id="start", name="Read")
                             + enc("event_msg", type="token_count", turn_id="turn", info={
                                 "total_token_usage": {"total_tokens": 13},
                             }) + enc("event_msg", type="task_complete", turn_id="turn"))
        unknown = base / "rollout-unknown.jsonl"
        unknown.write_bytes(enc("event_msg", type="task_complete", turn_id="unrelated"))
        for _ in range(3):
            adapter.scan(self.store, lambda: None)
        row = self.store.page({}, 20, None)[0]
        self.assertEqual((row["state"], row["tokens"], row["toolCalls"]), ("COMPLETED", 13, 1))
        self.assertEqual(len(self.store.page({}, 20, None)), 1)
        with self.store.tx(False) as db:
            self.assertTrue(any(json.loads(r[0])["bad"] for r in db.execute("SELECT body FROM sources")))

    def test_in_place_truncation_and_move_continue_one_turn_without_replaying_activity(self):
        base = self.root / "codex"
        base.mkdir()
        adapter = Codex(base)
        self.addCleanup(adapter.close)
        session = str(uuid4())
        path = base / f"rollout-active-{session}.jsonl"
        enc = self.codex_row
        path.write_bytes(enc("session_meta", id=session) + enc("event_msg", type="task_started", turn_id="turn"))
        adapter.scan(self.store, lambda: None)
        inode = path.stat().st_ino
        path.write_bytes(enc("response_item", type="function_call", turn_id="turn", call_id="call", name="Read"))
        self.assertEqual(path.stat().st_ino, inode)
        adapter.scan(self.store, lambda: None)
        moved = base / f"rollout-moved-{session}.jsonl"
        path.rename(moved)
        with moved.open("ab") as stream:
            stream.write(enc("response_item", type="function_call_output", call_id="call") +
                         enc("event_msg", type="task_complete", turn_id="turn"))
        for _ in range(3):
            adapter.scan(self.store, lambda: None)
        task = self.store.page({}, 20, None)[0]
        self.assertEqual(task["state"], "COMPLETED")
        self.assertEqual(task["toolCalls"], 1)
        self.assertEqual([row["type"] for row in task["activity"]], ["tool.started", "tool.completed"])
        self.assertEqual(self.store.snapshot("")["alerts"], [])

    def test_hot_discovery_rotates_past_initial_pages_for_both_providers(self):
        for cls, size in ((Codex, 170), (Claude, 90)):
            base = self.root / cls.id
            project = base / (datetime.now().strftime("%Y/%m/%d") if cls is Codex else "project")
            project.mkdir(parents=True)
            adapter = cls(base)
            self.addCleanup(adapter.close)
            for number in range(size):
                prior = project / f"rollout-{number:04d}.jsonl"
                prior.write_bytes(b"{}\n")
                os.utime(prior, (self.now / 1000, self.now / 1000))
            history = project / "rollout-0000.jsonl"
            if cls is Codex:
                past = self.codex_row("session_meta", id="past") + self.codex_row(
                    "event_msg", type="task_started", turn_id="past")
            else:
                past = json.dumps({"type": "user", "uuid": "past", "sessionId": "past",
                                   "timestamp": self.now, "message": {"content": "fixture"}}).encode() + b"\n"
            history.write_bytes(past)
            os.utime(history, (self.now / 1000 - 3600, self.now / 1000 - 3600))
            for _ in range(2):
                adapter.scan(self.store, lambda: None)
            new = project / "rollout-zz-new.jsonl"
            if cls is Codex:
                data = self.codex_row("session_meta", id="new") + self.codex_row(
                    "event_msg", type="task_started", turn_id="new")
            else:
                data = json.dumps({"type": "user", "uuid": "new", "sessionId": "new",
                                   "timestamp": self.now, "message": {"content": "fixture"}}).encode() + b"\n"
            new.write_bytes(data)
            for _ in range(8):
                adapter.scan(self.store, lambda: None)
                names = {row["turnId"] for row in self.store.page({"provider": cls.id}, 10, None)}
                if names == {"past", "new"}:
                    break
            self.assertEqual(names, {"past", "new"})
