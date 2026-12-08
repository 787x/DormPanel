"""Oracles for scoped requests, native tool evidence and late Codex counters."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from dormpanel_agent.adapters import Claude, Codex
from dormpanel_agent.hooks import observation
from dormpanel_agent.store import Store


class ThirdReviewTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.root = Path(root.name)
        self.now = 1796083200000
        for module in ("protocol", "store", "adapters"):
            mocked = patch(f"dormpanel_agent.{module}.clock", side_effect=lambda: self.now)
            mocked.start()
            self.addCleanup(mocked.stop)
        self.store = Store(self.root / "review.sqlite")

    def event(self, db, kind, order, turn="turn", **data):
        return self.store.ingest(db, {
            "version": 1, "id": f"{turn}-{order}-{kind}", "time": self.now,
            "type": kind, "sessionId": "session", "turnId": turn, "data": data, "order": order,
        }, "custom", "review")

    def task(self, turn="turn"):
        return next(row for row in self.store.page({}, 20, None) if row["turnId"] == turn)

    def test_hundreds_of_unrelated_tools_leave_wait_receipts_available(self):
        with self.store.tx() as db:
            self.event(db, "task.started", 1)
            for order in range(2, 302):
                self.event(db, "tool.completed", order, callId=f"ordinary-{order}")
            self.assertEqual(db.execute("SELECT COUNT(*) FROM request_receipts").fetchone()[0], 0)
            self.event(db, "approval.requested", 302, callId="needs-permission")
            self.event(db, "task.updated", 303, callId="needs-input", state="WAITING_USER")
        task = self.task()
        self.assertEqual(task["state"], "WAITING_USER")
        self.assertEqual({r["kind"] for r in task["requests"]}, {"PERMISSION", "INPUT"})
        self.assertEqual(len(self.store.snapshot("")["alerts"]), 2)
        self.assertFalse(task.get("requestsOverflow", False))

    def test_compacted_receipt_survives_restart_without_blocking_future_work(self):
        with patch("dormpanel_agent.store.MAX_REQUEST_RECEIPTS", 2):
            with self.store.tx() as db:
                self.event(db, "task.started", 1)
                for order in range(2, 22):
                    self.event(db, "approval.resolved", order, callId=f"closed-{order}")
                self.event(db, "tool.completed", 22, callId="input-closed", requestKind="INPUT")
                self.assertEqual(db.execute("SELECT COUNT(*) FROM request_receipts").fetchone()[0], 2)
                self.assertEqual(db.execute("SELECT length(bits) FROM request_receipt_filters").fetchone()[0], 2048)
            self.store = Store(self.root / "review.sqlite")
            self.store.restart()
            with self.store.tx() as db:
                self.event(db, "approval.requested", 23, callId="closed-21")
                self.event(db, "approval.requested", 23, callId="closed-21")
                self.event(db, "task.updated", 24, state="WAITING_USER", callId="input-closed")
                self.event(db, "approval.requested", 25, callId="new")
                self.event(db, "task.started", 1, turn="other")
                self.event(db, "approval.requested", 2, turn="other", callId="closed-21")
            self.assertEqual([r["requestId"] for r in self.task()["requests"]], ["new"])
            self.assertTrue(self.task()["requestsOverflow"])
            self.assertEqual([r["requestId"] for r in self.task("other")["requests"]], ["closed-21"])
            self.assertCountEqual([a["requestId"] for a in self.store.snapshot("")["alerts"]], ["new", "closed-21"])
            self.assertEqual(self.store.diagnostics()["counts"]["requestReceiptUncertain"], 2)
            with self.store.tx() as db:
                self.event(db, "task.completed", 26)
                self.assertEqual(db.execute("SELECT COUNT(*) FROM request_receipts").fetchone()[0], 0)
                self.assertEqual(db.execute("SELECT COUNT(*) FROM request_receipt_filters").fetchone()[0], 0)
            self.assertEqual(self.task()["state"], "COMPLETED")

    def test_shared_request_alert_ids_are_category_scoped(self):
        from dormpanel_agent.protocol import stable
        path = Path(__file__).resolve().parents[2] / "test-vectors/agent-v1/stream.json"
        vector = json.loads(path.read_text())["requestIdentity"]
        task = vector["frames"][0]["task"]["taskId"]
        self.assertEqual(vector["permissionAlertId"], stable(task, "wait", "PERMISSION", "call-A"))
        self.assertEqual(vector["inputAlertId"], stable(task, "wait", "INPUT", "call-A"))
        self.assertNotEqual(vector["inputAlertId"], vector["permissionAlertId"])

    def test_wait_identity_in_alerts_receipts_and_coverage(self):
        with self.store.tx() as db:
            self.event(db, "task.started", 1)
            self.event(db, "approval.requested", 2, callId="A")
            self.event(db, "approval.requested", 3, callId="A")
            self.event(db, "approval.resolved", 4, callId="A")
            self.event(db, "task.updated", 5, callId="A", state="WAITING_USER")
            self.event(db, "approval.resolved", 6, callId="A")
        alerts = self.store.snapshot("")["alerts"]
        self.assertEqual({(a["kind"], a["requestId"]) for a in alerts}, {("INPUT", "A"), ("PERMISSION", "A")})
        self.assertEqual(len({a["id"] for a in alerts}), 2)
        self.assertEqual([r["kind"] for r in self.task()["requests"]], ["INPUT"])
        self.store.restart()
        self.assertEqual(self.store.snapshot("")["alerts"], alerts)
        with self.store.tx() as db:
            self.event(db, "tool.completed", 7, callId="A", requestKind="INPUT")
        self.assertEqual(self.task()["state"], "WORKING")
        self.assertEqual(self.task()["requests"], [])

        self.store = Store(self.root / "parallel.sqlite")
        with patch("dormpanel_agent.store.MAX_ALERTS", 1):
            with self.store.tx() as db:
                self.event(db, "task.started", 1, turn="parallel")
                self.event(db, "approval.requested", 2, turn="parallel", callId="B")
                self.event(db, "task.updated", 3, turn="parallel", callId="B", state="WAITING_USER")
                self.event(db, "tool.completed", 4, turn="parallel", callId="B")
            self.assertEqual(len(self.task("parallel")["requests"]), 2)
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 1)
            with self.store.tx() as db:
                self.event(db, "approval.resolved", 5, turn="parallel", callId="B")
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 1)
            self.assertEqual([r["kind"] for r in self.task("parallel")["requests"]], ["INPUT"])

    def test_both_categories_can_have_independent_coverage_gaps(self):
        with patch("dormpanel_agent.store.MAX_ALERTS", 1):
            with self.store.tx() as db:
                self.event(db, "task.started", 1, turn="protected")
                self.event(db, "approval.requested", 2, turn="protected", callId="protected")
                self.event(db, "task.started", 1)
                self.event(db, "approval.requested", 2, callId="same")
                self.event(db, "task.updated", 3, state="WAITING_USER", callId="same")
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 2)
            with self.store.tx() as db:
                self.event(db, "approval.resolved", 4, callId="same")
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 1)
            with self.store.tx() as db:
                self.event(db, "tool.completed", 5, callId="same", requestKind="INPUT")
            self.assertEqual(self.store.snapshot("")["alertCoverageGaps"], 0)
            self.assertEqual(self.task()["requests"], [])

    def test_v3_receipts_keep_protection_without_using_new_budget(self):
        current = self.store
        with current.tx() as db:
            self.event(db, "task.started", 1)
            self.event(db, "approval.resolved", 2, callId="legacy")
            db.execute("DROP TABLE request_receipt_filters")
            db.execute("ALTER TABLE request_receipts DROP COLUMN legacy")
            db.execute("ALTER TABLE seen DROP COLUMN native_tool")
            db.execute("PRAGMA user_version=3")
        self.store = Store(self.root / "review.sqlite")
        self.assertEqual(self.store.host, current.host)
        with patch("dormpanel_agent.store.MAX_REQUEST_RECEIPTS", 1), self.store.tx() as db:
            self.event(db, "approval.requested", 3, callId="legacy")
            self.event(db, "approval.resolved", 4, callId="new-receipt")
            self.event(db, "approval.requested", 5, callId="future")
            self.assertEqual(db.execute("SELECT COUNT(*) FROM request_receipts WHERE legacy=0").fetchone()[0], 1)
        self.assertEqual([r["requestId"] for r in self.task()["requests"]], ["future"])
        self.assertTrue(self.task()["requestsOverflow"])

    def test_hook_first_and_transcript_first_converge_without_double_count(self):
        def run(name, hook_first):
            base = self.root / name
            base.mkdir()
            log = base / "session.jsonl"
            adapter = Claude(base)
            self.addCleanup(adapter.close)
            store = Store(base / "bridge.db")
            adapter.public_labels = True
            store.public_labels = True
            def append(uuid, kind, **values):
                with log.open("ab") as stream:
                    stream.write(json.dumps({"uuid": uuid, "type": kind, "sessionId": "session",
                                             "timestamp": self.now, **values}).encode() + b"\n")
                adapter.scan(store, lambda: None)
            def hook(kind, call_id):
                raw = observation({"hook_event_name": kind, "session_id": "session", "prompt_id": "prompt",
                                   "tool_use_id": call_id, "tool_name": "Edit"})
                with store.tx() as db:
                    store.claude_hook(db, raw, True)
            append("user", "user", promptId="prompt", message={"content": "test"})
            self.now += 100
            if hook_first:
                hook("PreToolUse", "call")
            append("assistant", "assistant", parentUuid="user", message={"content": [
                {"type": "tool_use", "id": "call", "name": "Edit", "input": {"file_path": "/fixture/test.py"}},
            ]})
            hook("PreToolUse", "call")
            result = store.snapshot("")["tasks"][0]
            self.assertTrue(result["fresh"])
            self.assertEqual((result["state"], result["action"], result["toolCalls"]), ("WORKING", "Edit", 1))
            self.assertEqual(result["files"][0]["label"], "test.py")
            self.assertEqual(len(result["activity"]), 1)
            self.assertEqual(store.snapshot("")["alerts"], [])
            self.now += 100
            append("tool-result", "user", parentUuid="assistant", message={"content": [
                {"type": "tool_result", "tool_use_id": "call"},
            ]})
            hook("PostToolUse", "call")
            append("ended", "assistant", parentUuid="tool-result", message={"stop_reason": "end_turn", "content": []})
            store.restart()
            hook("PreToolUse", "call")
            final = store.page({}, 10, None)[0]
            self.assertEqual((final["state"], final["toolCalls"], final["fresh"]), ("COMPLETED", 1, False))
            self.assertEqual(len(final["activity"]), 2)
            return (result["state"], result["action"], result["files"], result["sourceOrder"],
                    result["updatedAt"], result["observedAt"])
        start = self.now
        first = run("hook-first", True)
        self.now = start
        self.assertEqual(first, run("transcript-first", False))

    def test_late_cumulative_counts_update_or_invalidate_boundary(self):
        def run(name, late_after_start):
            base = self.root / name
            base.mkdir()
            log = base / "rollout-fixture.jsonl"
            store = Store(base / "bridge.db")
            adapter = Codex(base)
            self.addCleanup(adapter.close)
            def row(kind, turn, total=None):
                self.now += 100
                category = "session_meta" if kind == "meta" else "event_msg"
                payload = {"id": "session"} if kind == "meta" else {"type": kind, "turn_id": turn}
                if total is not None:
                    payload["info"] = {"total_token_usage": {"total_tokens": total}, "last_token_usage": {"total_tokens": total}}
                return json.dumps({"type": category, "timestamp": self.now, "payload": payload}).encode() + b"\n"
            rows = row("meta", "A") + row("task_started", "A") + row("token_count", "A", 10) + row("task_complete", "A")
            if late_after_start:
                rows += row("task_started", "B") + row("token_count", "B", 19) + row("token_count", "A", 12)
            else:
                rows += row("token_count", "A", 12) + row("task_started", "B") + row("token_count", "B", 19)
            log.write_bytes(rows)
            adapter.scan(store, lambda: None)
            adapter.scan(store, lambda: None)
            return {r["turnId"]: r["tokens"] for r in store.page({}, 10, None)}
        self.assertEqual(run("before", False), {"A": 12, "B": 7})
        self.assertEqual(run("after", True), {"A": 12, "B": None})
