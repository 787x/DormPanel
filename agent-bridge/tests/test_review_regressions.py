"""Regression oracles for collection, projection and retention."""
import json
import os
import sqlite3
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from dormpanel_agent.adapters import Codex
from dormpanel_agent.protocol import clock
from dormpanel_agent.store import Store, statistics


class ReviewRegressions(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.root = Path(home.name)
        self.logs = self.root / "logs"
        self.logs.mkdir()
        self.store = Store(self.root / "bridge.db")
        self.adapter = Codex(self.logs)
        self.addCleanup(self.adapter.close)

    def scan(self):
        self.adapter.scan(self.store, lambda: None)

    def row(self, kind, turn="turn", **extra):
        from datetime import datetime, timezone
        stamp = datetime.now(timezone.utc).isoformat()
        return json.dumps({"timestamp": stamp,
                           "type": "session_meta" if kind == "meta" else "event_msg",
                           "payload": {"id": turn, **extra} if kind == "meta" else
                           {"type": kind, "turn_id": turn, **extra}}, ensure_ascii=False).encode() + b"\n"

    def ingest(self, kind, order, turn="turn", data=None, origin="live", at=None):
        with self.store.tx() as db:
            return self.store.ingest(db, {
                "version": 1, "id": f"{turn}:{order}:{kind}", "type": kind, "sessionId": "session",
                "turnId": turn, "order": order, "time": clock() if at is None else at, "data": data or {},
            }, "custom", "test", origin)

    def test_split_recovery_and_live_discovery(self):
        self.scan()
        p = self.logs / "rollout-01.jsonl"
        start = self.row("task_started", ignored="较" * 48_000)
        end = self.row("task_complete", ignored="测" * 52_000)
        p.write_bytes(self.row("meta", "session") + start + end[:-17])
        self.scan()
        self.assertEqual(self.store.page({}, 10, None)[0]["state"], "THINKING")
        self.store = Store(self.root / "bridge.db")
        self.scan()
        with p.open("ab") as stream:
            stream.write(end[-17:])
        self.scan()
        task = self.store.page({}, 10, None)[0]
        self.assertEqual(task["state"], "COMPLETED")
        self.assertEqual(task["origin"], "live")
        with self.store.tx(False) as db:
            cursors = [json.loads(row[0]) for row in db.execute("SELECT body FROM sources")]
            self.assertEqual(cursors[0]["offset"], p.stat().st_size)
            self.assertEqual(statistics(db, 0, clock() + 50)["total"]["executions"], 1)
        self.assertEqual(len(self.store.snapshot("")["alerts"]), 1)

    def test_more_than_active_budget_of_historical_unknown_tasks(self):
        for i in range(75):
            self.ingest("task.started", 1, f"old-{i}", origin="backfill")
        self.assertEqual(self.store.snapshot("")["tasks"], [])
        self.ingest("task.started", 1, "new")
        self.ingest("task.updated", 2, "new", {"state": "WAITING_USER"})
        self.ingest("task.updated", 2, "old-0", {"state": "WORKING"})
        self.assertEqual({task["turnId"] for task in self.store.snapshot("")["tasks"]}, {"new", "old-0"})
        self.store.restart()
        self.assertEqual({row["observation"] for row in self.store.snapshot("")["tasks"]}, {"STALE"})
        self.ingest("task.completed", 3, "old-0")
        row = next(row for row in self.store.page({}, 100, None) if row["turnId"] == "old-0")
        self.assertEqual(row["state"], "COMPLETED")
        self.assertIsNotNone(row["endedAt"])

    def test_permission_identity_and_capacity_recovery(self):
        self.ingest("task.started", 1)
        self.ingest("approval.requested", 2, data={"callId": "a"})
        self.ingest("approval.requested", 3, data={"callId": "a"})
        client = self.store.pair(self.store.open_pairing(True), "first")["clientId"]
        alert = self.store.snapshot(client)["alerts"][0]
        self.assertTrue(self.store.acknowledge(client, alert["id"]))
        self.ingest("approval.requested", 4, data={"callId": "b"})
        self.ingest("approval.resolved", 3, data={"callId": "a"})
        snap = self.store.snapshot(client)
        self.assertEqual([entry["requestId"] for entry in snap["tasks"][0]["requests"]], ["b"])
        self.assertEqual(len(snap["alerts"]), 2)
        self.assertEqual(sum(entry["acknowledged"] for entry in snap["alerts"]), 1)

    def test_unidentified_request_is_ambiguous_and_restart_does_not_realert(self):
        self.ingest("task.started", 1)
        self.ingest("approval.requested", 2)
        self.ingest("approval.requested", 3)
        self.ingest("approval.resolved", 4)
        before = self.store.snapshot("")
        self.assertEqual(len(before["alerts"]), 1)
        self.assertTrue(before["tasks"][0]["requests"][0]["ambiguous"])
        self.store.restart()
        self.ingest("approval.requested", 3)
        self.assertEqual(self.store.snapshot("")["alerts"], before["alerts"])

    def test_unassociated_live_observation_recovered_after_restart_has_no_alert(self):
        self.ingest("task.completed", 2)
        self.store.restart()
        self.ingest("task.started", 1, origin="backfill")
        row = self.store.page({}, 10, None)[0]
        self.assertEqual(row["state"], "COMPLETED")
        self.assertEqual(row["origin"], "recovered")
        self.assertEqual(self.store.snapshot("")["alerts"], [])

    def test_pending_and_retention_have_safe_recovery(self):
        with patch("dormpanel_agent.store.MAX_PENDING", 3):
            for i in range(8):
                self.ingest("task.completed", 2, f"missing-{i}")
            self.ingest("task.started", 1, "valid")
            self.ingest("task.completed", 2, "valid")
            self.assertEqual(self.store.page({}, 10, None)[0]["state"], "COMPLETED")
            with self.store.tx(False) as db:
                self.assertLessEqual(db.execute("SELECT COUNT(*) FROM pending").fetchone()[0], 4)
        old = clock() - 3 * 86_400_000
        self.ingest("task.started", 1, "retained", origin="backfill", at=old)
        self.ingest("task.completed", 2, "retained", origin="backfill", at=old + 1)
        self.store.prune(1)
        self.store = Store(self.root / "bridge.db")
        self.ingest("task.started", 1, "retained", origin="backfill", at=old)
        self.assertNotIn("retained", {row["turnId"] for row in self.store.page({}, 100, None)})


    def test_large_record_probe_rollback_and_skip_oversize(self):
        p = self.logs / "rollout-large.jsonl"
        p.write_bytes(self.row("meta", "session") + self.row("task_started", text="测" * 115_000))
        self.scan()
        with self.store.tx(False) as db:
            body = json.loads(db.execute("SELECT body FROM sources").fetchone()[0])
        self.assertGreater(body["probe"], body["offset"])
        original = self.store.ingest
        def fail_after_ingest(*args, **kwargs):
            original(*args, **kwargs)
            raise RuntimeError("transaction fault")
        with patch.object(self.store, "ingest", side_effect=fail_after_ingest):
            with self.assertRaises(RuntimeError):
                self.adapter.tail(p, self.store, lambda: None)
        self.assertEqual(self.store.page({}, 10, None), [])
        with self.store.tx(False) as db:
            self.assertEqual(json.loads(db.execute("SELECT body FROM sources").fetchone()[0]), body)
        self.store = Store(self.root / "bridge.db")
        self.adapter.tail(p, self.store, lambda: None)
        self.assertEqual(self.store.page({}, 10, None)[0]["state"], "THINKING")
        with p.open("ab") as stream:
            stream.write(b"x" * 650_000 + b"\n" + self.row("task_complete"))
        for _ in range(4):
            self.adapter.tail(p, self.store, lambda: None)
        with self.store.tx(False) as db:
            final = json.loads(db.execute("SELECT body FROM sources").fetchone()[0])
        self.assertTrue(final["bad"])
        self.assertEqual(final["offset"], p.stat().st_size)
        self.assertEqual(self.store.page({}, 10, None)[0]["state"], "COMPLETED")

    def test_dated_live_session_bypasses_large_backfill_queue(self):
        from datetime import datetime
        old = self.logs / "old"
        old.mkdir()
        for index in range(2050):
            path = old / f"rollout-{index}.jsonl"
            path.write_bytes(b"bad\n")
            os.utime(path, (100, 100))
        today = self.logs / datetime.now().strftime("%Y/%m/%d")
        today.mkdir(parents=True)
        self.scan()
        p = today / "rollout-current.jsonl"
        p.write_bytes(self.row("meta", "live-session") + self.row("task_started") + self.row("task_complete"))
        self.scan()
        self.assertEqual(self.store.snapshot("")["providers"][0]["state"], "PARTIAL")
        self.assertEqual(len(self.store.snapshot("")["alerts"]), 1)
        self.assertEqual(self.store.page({}, 10, None)[0]["state"], "COMPLETED")

    def test_rotation_keeps_turn_plan_and_usage_and_deduplicates(self):
        from datetime import datetime, timezone
        def tool(key, name, arguments=None, input_value=None):
            return json.dumps({"timestamp": datetime.now(timezone.utc).isoformat(), "type": "response_item",
                               "payload": {"type": "function_call", "name": name, "call_id": key,
                                           "arguments": json.dumps(arguments), "input": input_value}}).encode() + b"\n"
        p = self.logs / "rollout-rotate.jsonl"
        meta, start = self.row("meta", "session", cwd="/parent/Label"), self.row("task_started")
        p.write_bytes(meta + start + tool("pre", "Read") + self.row(
            "token_count", info={"total_token_usage": {"total_tokens": 1}, "last_token_usage": {"total_tokens": 1}}))

        self.scan()
        p.rename(self.logs / "rollout-old.jsonl")
        plan = tool("plan", "update_plan", {"plan": [{"step": "Safe step", "status": "completed"}]})
        patch_row = tool("patch", "apply_patch", input_value="*** Update File: /private/safe.txt\nignored code")
        usage = self.row("token_count", info={"total_token_usage": {"total_tokens": 10}, "last_token_usage": {"total_tokens": 10}})
        self.adapter.public_labels = True
        self.store.public_labels = True
        p.write_bytes(meta + start + plan + patch_row + usage + self.row("task_complete"))
        for _ in range(3):
            self.scan()
        task = self.store.page({}, 10, None)[0]
        self.assertEqual(task["tokens"], 10)
        self.assertEqual(task["state"], "COMPLETED")
        self.assertEqual(task["toolCalls"], 3)
        self.assertEqual(task["plan"][0]["title"], "Safe step")
        self.assertEqual(task["files"][0]["label"], "safe.txt")
        self.assertNotIn("/private/safe.txt", json.dumps(task))
        self.store.public_labels = False
        hidden = json.dumps(self.store.page({}, 10, None))
        self.assertNotIn("Safe step", hidden)
        self.assertNotIn("safe.txt", hidden)
        self.assertEqual(self.store.snapshot("")["alerts"], [])

    def test_codex_session_counter_baseline_survives_second_turn_rotation(self):
        p = self.logs / "rollout-counter.jsonl"
        def usage(turn, total):
            return self.row("token_count", turn, info={"total_token_usage": {"total_tokens": total},
                                                      "last_token_usage": {"total_tokens": 10}})
        meta = self.row("meta", "session")
        first, second = self.row("task_started", "first"), self.row("task_started", "second")
        p.write_bytes(meta + first + usage("first", 10) + self.row("task_complete", "first") +
                      second + usage("second", 30))
        self.scan()
        p.rename(self.logs / "rollout-previous.jsonl")
        p.write_bytes(meta + second + usage("second", 50) + self.row("task_complete", "second"))
        self.scan()
        self.scan()
        tasks = {row["turnId"]: row for row in self.store.page({}, 10, None)}
        self.assertEqual(tasks["first"]["tokens"], 10)
        self.assertEqual(tasks["second"]["tokens"], 40)
        self.assertEqual(tasks["second"]["state"], "COMPLETED")

    def test_alert_capacity_recovers_despite_unread_clients(self):
        first = self.store.pair(self.store.open_pairing(True), "first")["clientId"]
        second = self.store.pair(self.store.open_pairing(True), "second")["clientId"]
        with patch("dormpanel_agent.store.MAX_ALERTS", 3), patch("dormpanel_agent.store.MAX_NORMAL_ALERTS", 2):
            for index in range(5):
                self.ingest("task.started", 1, f"done-{index}")
                self.ingest("task.completed", 2, f"done-{index}")
            self.assertEqual(len(self.store.snapshot(first)["alerts"]), 2)
            self.ingest("task.started", 1)
            for index in range(4):
                self.ingest("approval.requested", index + 2, data={"callId": f"req-{index}"})
            pressure = self.store.snapshot(first)
            self.assertTrue(pressure["alertsOverflow"])
            self.assertEqual(len(pressure["tasks"][0]["requests"]), 4)
            self.ingest("approval.resolved", 6, data={"callId": "req-0"})
            self.ingest("approval.requested", 7, data={"callId": "req-new"})
            current = self.store.snapshot(first)
            self.assertTrue(current["alertsOverflow"])
            self.assertEqual(current["alertCoverageGaps"], 1)
            alert = next(a for a in current["alerts"] if a["requestId"] == "req-new")
            self.assertTrue(self.store.acknowledge(first, alert["id"]))
            self.assertFalse(next(a for a in self.store.snapshot(second)["alerts"]
                                  if a["id"] == alert["id"])["acknowledged"])
            self.assertEqual(self.store.diagnostics()["counts"]["alertsDropped"], 1)

    def test_v1_migration_and_compact_retention_keep_identity(self):
        from dormpanel_agent.store import SCHEMA
        path = self.root / "v1.sqlite"
        with sqlite3.connect(path) as db:
            db.executescript(SCHEMA + "PRAGMA user_version=1;")
            db.execute("INSERT INTO meta VALUES ('host','existing-host')")
            db.execute("INSERT INTO clients VALUES ('existing-client','digest','label',1)")
            db.execute("INSERT INTO seen VALUES ('legacy-event')")
        db.close()
        migrated = Store(path, disk_mib=1)
        self.assertEqual(migrated.host, "existing-host")
        with migrated.tx(False) as db:
            self.assertEqual(db.execute("PRAGMA user_version").fetchone()[0], 4)
            self.assertEqual(db.execute("SELECT label FROM clients").fetchone()[0], "label")
            self.assertGreater(db.execute("SELECT event_time FROM seen").fetchone()[0], 0)
        old = clock() - 5 * 86_400_000
        full = False
        for chunk in range(200):
            try:
                with migrated.tx() as db:
                    db.executemany("INSERT INTO seen(id,event_time) VALUES (?,?)",
                                   ((f"old-{i:010d}" + "x" * 75, old) for i in range(chunk * 200, (chunk + 1) * 200)))
            except sqlite3.OperationalError as error:
                self.assertEqual(error.sqlite_errorcode, sqlite3.SQLITE_FULL)
                full = True
                break
        self.assertTrue(full, "small SQLite budget never became full")
        for _ in range(16):
            migrated.prune(1)
        with migrated.tx() as db:
            migrated.ingest(db, {"version": 1, "type": "task.started", "sessionId": "restored",
                                 "turnId": "first", "id": "after-prune", "time": clock(),
                                 "order": 1}, "custom", "maintenance")
        self.assertEqual(migrated.page({}, 10, None)[0]["turnId"], "first")
        self.assertEqual(Store(path, disk_mib=1).host, "existing-host")
        with migrated.tx(False) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM seen WHERE id LIKE 'old-%'").fetchone()[0], 0)
            self.assertGreater(db.execute("PRAGMA freelist_count").fetchone()[0], 0)
