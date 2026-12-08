import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

from dormpanel_agent.adapters import Codex, Claude, Antigravity
from dormpanel_agent.demo import advance
from dormpanel_agent.protocol import clock, decode, normalize, reduce_task, stable
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store, statistics

VECTORS = Path(__file__).resolve().parents[2] / "test-vectors" / "agent-v1"
STAMP = "2026-12-01T00:00:00.000Z"


def raw(kind, order, data=None, turn="turn", session="session"):
    return {"version": 1, "id": f"{session}:{turn}:{order}", "type": kind, "sessionId": session,
            "turnId": turn, "time": clock(), "order": order, "data": data or {}}


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.store = Store(self.root / "bridge.db", window=8)

    def ingest(self, event, origin="live"):
        with self.store.tx() as db:
            return self.store.ingest(db, event, "custom", "test", origin)

    def task(self, turn="turn"):
        key = stable(self.store.host, "custom", "test", "session", turn, turn)
        with self.store.tx(False) as db:
            row = db.execute("SELECT body FROM tasks WHERE id=?", (key,)).fetchone()
            return json.loads(row[0]) if row else None

    def test_vectors(self):
        fixture = json.loads((VECTORS / "stream.json").read_text())
        start = fixture["input"]
        event = normalize(start, fixture["snapshot"]["hostId"], "custom", "fixture")
        self.assertEqual(event, fixture["frames"][0]["event"])
        with patch("dormpanel_agent.protocol.clock", return_value=event["time"]):
            reduced = reduce_task(None, event, "fixture-boot")
        with patch("dormpanel_agent.store.clock", return_value=event["time"]):
            reduced = self.store.visible_task(reduced, (event["time"], 0))
        self.assertEqual(reduced, fixture["frames"][0]["task"])
        self.assertEqual(event["taskId"], fixture["expected"]["taskId"])
        self.assertIsNone(fixture["frames"][0]["task"]["tokens"])
        for case in fixture["invalidInputs"]:
            with self.assertRaises(ValueError):
                normalize(case, event["hostId"], "custom", "fixture")

    def test_demo_uses_projection_and_distinguishes_unavailable_provider(self):
        advance(self.store, 0)
        first = self.store.snapshot("")
        self.assertEqual(len(first["tasks"]), 4)
        self.assertEqual(len({task["taskId"] for task in first["tasks"]}), 4)
        advance(self.store, 1)
        state = self.store.snapshot("")
        self.assertEqual({task["state"] for task in state["tasks"]}, {"UNKNOWN"})
        self.assertEqual(state["providers"][0]["state"], "UNAVAILABLE")
        advance(self.store, 2)
        self.assertEqual(self.store.snapshot("")["providers"][0]["state"], "DEMO")

    def test_state_usage_and_rollback(self):
        start = raw("task.started", 1)
        with self.assertRaises(RuntimeError):
            with self.store.tx() as db:
                self.store.ingest(db, start, "custom", "test")
                raise RuntimeError("simulated failed commit")
        self.assertIsNone(self.task())
        self.ingest(start, "backfill")
        self.assertFalse(self.task()["fresh"])
        self.ingest(raw("tool.started", 2, {"tool": "Read", "callId": "call"}))
        self.ingest(raw("tool.completed", 3, {"error": True, "callId": "call"}))
        self.assertEqual(self.task()["state"], "WORKING")
        self.assertIsNone(self.task()["tokens"])
        self.ingest(raw("usage.updated", 4, {"mode": "cumulative", "tokens": 4}))
        self.ingest(raw("usage.updated", 5, {"mode": "cumulative", "tokens": 6}))
        self.ingest(raw("usage.updated", 6, {"mode": "cumulative", "tokens": 5}))
        self.ingest(raw("usage.updated", 7, {"mode": "delta", "tokens": 9}))
        self.ingest(raw("approval.requested", 8, {"callId": "new-call"}))
        self.assertEqual(self.task()["wait"], "PERMISSION")
        unrelated = raw("tool.completed", 9, {"callId": "unrelated"})
        self.ingest(unrelated)
        self.assertEqual(self.task()["wait"], "PERMISSION")
        self.assertIsNone(self.ingest(raw("task.updated", 2, {"state": "THINKING"})))
        self.ingest(raw("task.completed", 10))
        self.ingest(raw("task.updated", 11, {"state": "WORKING"}))
        self.assertEqual(self.task()["state"], "COMPLETED")
        self.assertEqual(self.task()["tokens"], 6)
        self.ingest(raw("task.started", 1, turn="second"))
        self.assertEqual(self.task("second")["state"], "THINKING")
        delta = raw("usage.updated", 2, {"mode": "delta", "tokens": 3}, turn="second")
        self.ingest(delta)
        self.ingest(delta)
        self.assertEqual(self.task("second")["tokens"], 3)
        first = self.store.snapshot("")
        self.store.restart()
        second = self.store.snapshot("")
        self.assertEqual(first["hostId"], second["hostId"])
        self.assertNotEqual(first["epoch"], second["epoch"])
        self.assertEqual([row["observation"] for row in second["tasks"]], ["STALE"])
        self.assertEqual(next(row for row in self.store.page({}, 10, None)
                              if row["turnId"] == "second")["observation"], "STALE")
        self.assertIsNone(self.ingest(delta))
        with self.store.tx(False) as db:
            result = statistics(db, 0, clock() + 2000)["total"]
        self.assertEqual(result["executions"], 2)
        self.assertEqual(result["tokens"], 9)
        self.assertEqual(result["toolCalls"], 1)
        self.assertEqual(len(second["alerts"]), 2)

    def test_early_event_and_retention(self):
        self.ingest(raw("task.failed", 2, turn="old"), "backfill")
        start = raw("task.started", 1, turn="old")
        self.ingest(start, "backfill")
        self.assertEqual(self.task("old")["state"], "FAILED")
        self.ingest(raw("task.started", 1, turn="active"))
        self.store.prune(0)
        self.assertIsNone(self.task("old"))
        self.assertIsNotNone(self.task("active"))
        self.assertIsNone(self.ingest(start))
        self.assertIsNone(self.task("old"))

    def test_codex_partial_append_replay_and_rotation(self):
        path = self.root / "rollout-one.jsonl"
        adapter = Codex(self.root)
        def row(category, payload):
            return json.dumps({"timestamp": STAMP, "type": category, "payload": payload}).encode()
        meta = row("session_meta", {"id": "s1", "cwd": "/secret/project", "cli_version": "0.163.0"})
        start = row("event_msg", {"type": "task_started", "turn_id": "t1"})
        finish = row("event_msg", {"type": "task_complete", "turn_id": "t1", "last_agent_message": "secret"})
        path.write_bytes(meta + b"\n" + start + b"\n" + finish[:25])
        adapter.scan(self.store, lambda: None)
        state = self.store.snapshot("")
        self.assertEqual(state["tasks"], [])
        self.assertEqual(self.store.page({}, 10, None)[0]["origin"], "backfill")
        with path.open("ab") as f:
            f.write(finish[25:] + b"\n")
        Codex(self.root).scan(self.store, lambda: None)
        state = self.store.snapshot("")
        self.assertEqual(state["tasks"], [])
        self.assertEqual(len(state["alerts"]), 0)
        path.rename(self.root / "rollout-rotated.jsonl")
        next_start = row("event_msg", {"type": "task_started", "turn_id": "t2"})
        path.write_bytes(meta + b"\n" + next_start + b"\n{bad}\n")
        Codex(self.root).scan(self.store, lambda: None)
        state = self.store.snapshot("")
        self.assertEqual(state["tasks"], [])
        self.assertIn("t2", {row["turnId"] for row in self.store.page({}, 10, None)})
        self.assertEqual(len(state["alerts"]), 0)
        self.assertNotIn("/secret/project", json.dumps(state))
        self.assertEqual(state["providers"][0]["state"], "PARTIAL")
        path.write_bytes(meta + b"\n" + row("event_msg", {"type": "task_started", "turn_id": "t3"}) + b"\n")
        Codex(self.root).scan(self.store, lambda: None)
        self.assertEqual({task["turnId"] for task in self.store.page({}, 10, None)}, {"t1", "t2", "t3"})

    def test_codex_late_terminal_uses_explicit_turn(self):
        adapter, context = Codex(self.root), {}
        def row(category, **payload):
            return {"timestamp": STAMP, "type": category, "payload": payload}
        adapter.project(row("session_meta", id="session"), context)
        first = adapter.project(row("event_msg", type="task_started", turn_id="first"), context)
        second = adapter.project(row("event_msg", type="task_started", turn_id="second"), context)
        delayed = adapter.project(row("event_msg", type="task_complete", turn_id="first"), context)
        with self.store.tx() as db:
            for record in first + second + delayed:
                self.store.ingest(db, record, "codex", "codex", "backfill")
        outcomes = {item["turnId"]: item["state"] for item in self.store.page({"provider": "codex"}, 10, None)}
        self.assertEqual(outcomes, {"first": "COMPLETED", "second": "THINKING"})

    def test_claude_and_antigravity(self):
        claude = Claude(self.root)
        path = self.root / "claude.jsonl"
        rows = [
            {"type": "user", "uuid": "u1", "message": {"content": "private"}},
            {"type": "assistant", "uuid": "a1", "message": {"content": [{"type": "tool_use", "id": "tool1",
             "name": "Edit", "input": {"file_path": "/private/source.java", "new_string": "dont_copy"}}]}},
            {"type": "user", "uuid": "u2", "message": {"content": [{"type": "tool_result", "tool_use_id": "tool1",
             "is_error": True}]}},
            {"type": "assistant", "uuid": "a2", "message": {"content": [], "stop_reason": "end_turn", "id": "m2",
             "usage": {"input_tokens": 5, "output_tokens": 3}}},
            {"type": "user", "uuid": "u3", "message": {"content": "next"}},
        ]
        path.write_text("".join(json.dumps(dict(row, timestamp=STAMP, sessionId="claude-session")) + "\n"
                              for row in rows))
        with self.store.tx() as db:
            self.assertIsNone(self.store.claude_hook(db, {
                "sessionId": "claude-session", "promptId": "prompt1", "type": "tool.completed", "callId": "tool1",
                "data": {"callId": "tool1", "error": True},
            }, False))
        claude.scan(self.store, lambda: None)
        result = self.store.page({"provider": "claude"}, 10, None)
        self.assertEqual({task["turnId"] for task in result}, {"u1", "u3"})
        initial = next(task for task in result if task["turnId"] == "u1")
        self.assertEqual(initial["state"], "COMPLETED")
        self.assertEqual(initial["tokens"], 8)
        self.assertEqual(len(initial["activity"]), 2)
        self.assertNotIn("dont_copy", json.dumps(initial))
        anti = Antigravity(self.root)
        self.assertEqual(self.store.snapshot("")["alerts"], [])
        path = self.root / "conversation" / ".system_generated" / "logs" / "transcript.jsonl"
        path.parent.mkdir(parents=True)
        rows = [{"type": "USER_INPUT", "source": "USER_EXPLICIT", "id": "a1"},
                {"type": "PLANNER_RESPONSE", "status": "DONE", "id": "a2"},
                {"type": "task_complete", "id": "a3"},
                {"type": "USER_INPUT", "source": "USER_EXPLICIT", "id": "a4"},
                {"type": "PLANNER_RESPONSE", "status": "RUNNING", "id": "a5",
                 "tool_calls": [{"name": "ask_question"}]}]
        path.write_text("".join(json.dumps(dict(row, timestamp=STAMP)) + "\n" for row in rows))
        anti.scan(self.store, lambda: None)
        result = self.store.page({"provider": "antigravity"}, 10, None)
        self.assertEqual({task["state"] for task in result}, {"WAITING_USER", "COMPLETED"})
        self.assertEqual(next(task for task in result if task["state"] == "WAITING_USER")["wait"], "INPUT")

    def test_security_and_stream(self):
        app = create_app(self.store)
        with TestClient(app, base_url="https://testserver", client=("127.0.0.1", 50000)) as client:
            self.assertEqual(client.get("/v1/tasks").status_code, 401)
            self.assertEqual(client.get("/v1/health", headers={"Origin": "https://other"}).status_code, 403)
            code = self.store.open_pairing(True)
            for _ in range(5):
                self.assertEqual(client.post("/v1/pair", json={"code": "wrong", "label": "display"}).status_code, 403)
            self.assertEqual(client.post("/v1/pair", json={"code": code, "label": "display"}).status_code, 403)
            code = self.store.open_pairing()
            with self.store.tx() as db:
                db.execute("UPDATE pairing SET expiry=0")
            self.assertEqual(client.post("/v1/pair", json={"code": code, "label": "display"}).status_code, 403)
            def pairing(ack):
                response = client.post("/v1/pair", json={"code": self.store.open_pairing(ack), "label": "display"})
                self.assertEqual(response.status_code, 200)
                return response.json()
            observe, manage = pairing(False), pairing(True)
            headers = {"Authorization": "Bearer " + observe["token"]}
            writer = {"Authorization": "Bearer " + self.store.publisher("test")}
            self.assertEqual(client.post("/v1/events", json=raw("task.started", 1), headers=headers).status_code, 401)
            self.assertEqual(client.get("/v1/clients", headers=headers).status_code, 404)
            self.assertEqual(client.post("/v1/commands", json={"command": "true"}, headers=headers).status_code, 404)
            before = client.get("/v1/snapshot", headers=headers).json()
            self.assertEqual(client.post("/v1/events", json=raw("task.started", 1), headers=writer).status_code, 200)
            with client.websocket_connect(f"wss://testserver/v1/events?epoch={before['epoch']}&cursor={before['cursor']}",
                                          headers=headers) as ws:
                frame = ws.receive_json()
                self.assertEqual(frame["type"], "task.started")
                self.assertEqual(frame["delivery"], "replay")
                self.assertEqual(ws.receive_json()["type"], "ready")
                client.post("/v1/events", json=raw("task.updated", 2, {"state": "WAITING_USER"}), headers=writer)
                alert = ws.receive_json()["alert"]
                self.assertEqual(client.post(f"/v1/alerts/{alert['id']}/ack", headers=headers).status_code, 403)
                auth_admin = {"Authorization": "Bearer " + manage["token"]}
                self.assertEqual(client.post(f"/v1/alerts/{alert['id']}/ack", headers=auth_admin).status_code, 200)
                frame = ws.receive_json()
                while frame["type"] == "ready":
                    frame = ws.receive_json()
                self.assertEqual(frame["type"], "cursor")
                self.assertNotIn("alertId", frame)
                with self.store.tx() as db:
                    db.execute("DELETE FROM clients WHERE id=?", (observe["clientId"],))
                self.assertEqual(client.get("/v1/snapshot", headers=headers).status_code, 401)
                close = ws.receive()
                while close["type"] == "websocket.send":
                    close = ws.receive()
                self.assertEqual(close["code"], 4401)
            self.assertEqual(client.get("/v1/alerts", headers=auth_admin).json()["items"][0]["acknowledged"], True)
            wrong = dict(raw("task.started", 3), provider="claude")
            self.assertEqual(client.post("/v1/events", json=wrong, headers=writer).status_code, 400)
            self.assertEqual(client.post("/v1/events", json={"value": "x" * 20_000}, headers=writer).status_code, 413)
            leak = "private-key-never-print"
            response = client.get("/v1/tasks?start=" + leak, headers=auth_admin)
            self.assertEqual(response.status_code, 422)
            self.assertNotIn(leak, response.text)

    def test_invalid_limits(self):
        for bad in (b"[]" , b'{"a":NaN}', b'{"a":' + b"[" * 12 + b"0" + b"]" * 12 + b"}"):
            with self.assertRaises(ValueError):
                decode(bad)
        for sequence in range(1, 10):
            self.ingest(raw("task.started" if sequence == 1 else "task.updated", sequence,
                            {} if sequence == 1 else {"state": "WORKING"}))
        client = self.store.pair(self.store.open_pairing(), "display")["clientId"]
        snapshot = self.store.snapshot(client)
        self.assertEqual(self.store.batch(snapshot["epoch"], 0, client)[0], "reset")
