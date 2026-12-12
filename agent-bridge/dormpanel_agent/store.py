"""Transactional SQLite state, source cursors and resumable publication."""
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import hashlib
import json
import secrets
import sqlite3
from uuid import uuid4
from zoneinfo import ZoneInfo

from .protocol import (
    MAX_ACTIVE, MAX_ALERTS, SESSION_EVENTS, TERMINAL, VERSION, WINDOW, clock, encode, identifier,
    account_wait, normalize, reduce_task, request_key, requested_kind, resolved_kind, stable,
)

DAY = 86_400_000
ACTIVE_AGE = 120_000
RECENT_AGE = DAY
WAIT_AGE = 3 * DAY
MAX_STALE_WAITS = 48
PENDING_AGE = 900_000
MAX_PENDING = 1024
MAX_REQUEST_RECEIPTS = 512
RECEIPT_FILTER_BYTES = 2048
ALERT_REQUEST_MATCH = """json_extract(r.value,'$.requestId')=json_extract(a.body,'$.requestId')
                         AND json_extract(r.value,'$.kind')=json_extract(a.body,'$.kind')"""
MAX_NORMAL_ALERTS = 96
TERMINAL_EVENT_TYPES = {"task.completed", "task.failed", "task.cancelled"}

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS seen (id TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS pending (id TEXT PRIMARY KEY, task TEXT NOT NULL, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS publishers_history (
    task TEXT PRIMARY KEY, source_order INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS stream (seq INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS tasks (
    id TEXT PRIMARY KEY, provider TEXT NOT NULL, project TEXT, state TEXT NOT NULL,
    started INTEGER NOT NULL, ended INTEGER, body TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS tasks_page ON tasks (started DESC, id DESC);
CREATE INDEX IF NOT EXISTS tasks_ended ON tasks (ended);
CREATE TABLE IF NOT EXISTS sessions (id TEXT PRIMARY KEY, updated INTEGER, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS alerts (
    id TEXT PRIMARY KEY, task TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    created INTEGER NOT NULL, body TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS clients (
    id TEXT PRIMARY KEY, token TEXT UNIQUE NOT NULL, label TEXT NOT NULL, ack INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS acknowledgements (
    alert TEXT REFERENCES alerts(id) ON DELETE CASCADE,
    client TEXT REFERENCES clients(id) ON DELETE CASCADE,
    time INTEGER NOT NULL, PRIMARY KEY (alert, client)
);
CREATE TABLE IF NOT EXISTS pairing (
    digest TEXT PRIMARY KEY, expiry INTEGER NOT NULL, attempts INTEGER NOT NULL, ack INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS sources (id TEXT PRIMARY KEY, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS providers (id TEXT PRIMARY KEY, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS publishers (id TEXT PRIMARY KEY, token TEXT UNIQUE NOT NULL);
CREATE TABLE IF NOT EXISTS active_tasks (
    task TEXT PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE, observed INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS active_age ON active_tasks(observed);
CREATE TABLE IF NOT EXISTS diagnostics (id TEXT PRIMARY KEY, count INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS claude_refs (
    session TEXT NOT NULL, ref TEXT NOT NULL, turn TEXT, touched INTEGER NOT NULL,
    PRIMARY KEY(session,ref)
);
CREATE INDEX IF NOT EXISTS claude_ref_age ON claude_refs(touched);
CREATE TABLE IF NOT EXISTS claude_hooks (
    id TEXT PRIMARY KEY, session TEXT NOT NULL, received INTEGER NOT NULL, body TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS claude_hook_session ON claude_hooks(session,received);
CREATE INDEX IF NOT EXISTS claude_hook_age ON claude_hooks(received);
"""


class BudgetError(Exception):
    pass


def digest(secret):
    return hashlib.sha256(secret.encode("utf-8")).hexdigest()


class Store:
    def __init__(self, path, disk_mib=128, window=WINDOW):
        self.path = path
        self.public_labels = False
        self.window = window
        self.disk_bytes = disk_mib * 1024 * 1024
        with self.connect() as db:
            db.execute("PRAGMA journal_mode=WAL")
        with self.tx() as db:
            schema = db.execute("PRAGMA user_version").fetchone()[0]
            if schema not in (0, 1, 2, 3, 4) or (schema == 0 and db.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' LIMIT 1"
            ).fetchone()):
                raise ValueError("unsupported database schema")
            if schema < 2:
                for statement in SCHEMA.split(";"):
                    if statement.strip():
                        db.execute(statement)
                for table, column in (("seen", "event_time INTEGER"), ("pending", "received INTEGER"),
                                      ("sources", "touched INTEGER"), ("sources", "file_id TEXT"),
                                      ("publishers_history", "retired INTEGER")):
                    db.execute(f"ALTER TABLE {table} ADD COLUMN {column}")
                for table, column in (("seen", "event_time"), ("pending", "received"), ("sources", "touched"),
                                      ("publishers_history", "retired")):
                    db.execute(f"UPDATE {table} SET {column}=? WHERE {column} IS NULL", (clock(),))
                    db.execute(f"CREATE INDEX {table}_age ON {table}({column})")
                db.execute("CREATE INDEX sources_file ON sources(file_id)")
                db.execute("CREATE INDEX pending_task ON pending(task)")
                db.execute("PRAGMA user_version=2")
            if schema < 3:
                db.execute("ALTER TABLE active_tasks ADD COLUMN stale INTEGER NOT NULL DEFAULT 1")
                db.execute("""CREATE TABLE request_receipts (
                    task TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
                    request TEXT NOT NULL, kind TEXT NOT NULL,
                    PRIMARY KEY(task,request,kind)
                ) WITHOUT ROWID""")
                if schema:
                    now = clock()
                    db.execute("""INSERT OR IGNORE INTO active_tasks(task,observed,stale)
                        SELECT id, json_extract(body,'$.observedAt'),1 FROM tasks WHERE ended IS NULL
                        AND id NOT IN (SELECT task FROM active_tasks)
                        AND json_extract(body,'$.observedAt') BETWEEN ? - CASE
                            WHEN json_extract(body,'$.wait') IS NULL THEN ? ELSE ? END AND ?
                        ORDER BY json_extract(body,'$.wait') IS NOT NULL DESC,
                                 json_extract(body,'$.observedAt') DESC,id
                        LIMIT MAX(0,?-(SELECT COUNT(*) FROM active_tasks))""",
                               (now, RECENT_AGE, WAIT_AGE, now, MAX_ACTIVE))
                db.execute("PRAGMA user_version=3")
            if schema < 4:
                # Old receipts cannot always distinguish generic and typed evidence.
                # Preserve their protection without charging the new per-task budget.
                db.execute("ALTER TABLE request_receipts ADD COLUMN legacy INTEGER NOT NULL DEFAULT 1")
                db.execute("ALTER TABLE seen ADD COLUMN native_tool INTEGER NOT NULL DEFAULT 0")
                db.execute("""CREATE TABLE request_receipt_filters (
                    task TEXT PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
                    bits BLOB NOT NULL
                ) WITHOUT ROWID""")
                db.execute("""INSERT OR IGNORE INTO request_receipts(task,request,kind,legacy)
                    SELECT t.id,j.value,json_extract(a.body,'$.kind'),1 FROM tasks t
                    JOIN alerts a ON a.task=t.id, json_each(t.body,'$.resolvedRequests') j
                    WHERE t.ended IS NULL AND j.value=json_extract(a.body,'$.requestId')
                    AND json_extract(a.body,'$.kind') IN ('PERMISSION','INPUT')""")
                db.execute("DELETE FROM request_receipts WHERE task IN (SELECT id FROM tasks WHERE ended IS NOT NULL)")
                db.execute("PRAGMA user_version=4")
                if schema:
                    db.execute("DELETE FROM stream")
                    db.execute("UPDATE meta SET value=? WHERE key='epoch'", (str(uuid4()),))
                    db.execute("DELETE FROM sqlite_sequence WHERE name='stream'")
            for key in ("host", "epoch", "boot", "replayFloor"):
                db.execute("INSERT OR IGNORE INTO meta VALUES (?,?)", (key, "0" if key == "replayFloor" else str(uuid4())))
            self.host = self.meta(db, "host")

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, isolation_level=None, timeout=3)
        try:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("PRAGMA synchronous=FULL")
            db.execute("PRAGMA journal_size_limit=4194304")
            db.execute("PRAGMA wal_autocheckpoint=256")
            page = db.execute("PRAGMA page_size").fetchone()[0]
            db.execute(f"PRAGMA max_page_count={self.disk_bytes // page}")
            yield db
        finally:
            db.close()

    @contextmanager
    def tx(self, write=True):
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            try:
                yield db
                db.commit()
            except BaseException:
                db.rollback()
                raise

    @staticmethod
    def meta(db, key):
        return db.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()[0]

    def restart(self):
        with self.tx() as db:
            db.execute("UPDATE meta SET value=? WHERE key='boot'", (str(uuid4()),))
            db.execute("DELETE FROM stream")
            db.execute("UPDATE meta SET value=? WHERE key='epoch'", (str(uuid4()),))
            db.execute("DELETE FROM providers")
            db.execute("UPDATE active_tasks SET stale=1")
            self.expire_activity(db, clock())
            self.publish(db, {"type": "host.status"})

    def head(self, db):
        return db.execute("SELECT COALESCE(MAX(seq),0) FROM stream").fetchone()[0]

    def publish(self, db, patch, client=None):
        body = {"version": VERSION, "hostId": self.host, "epoch": self.meta(db, "epoch"), **patch}
        cursor = db.execute("INSERT INTO stream(body) VALUES (?)", (encode([client, body]),))
        db.execute("DELETE FROM stream WHERE seq<=?", (cursor.lastrowid - self.window,))
        return cursor.lastrowid

    @staticmethod
    def diagnose(db, reason):
        db.execute("""INSERT INTO diagnostics VALUES (?,1)
                      ON CONFLICT(id) DO UPDATE SET count=count+1""", (reason,))

    def diagnostics(self):
        from pathlib import Path
        counts = {}
        for key, suffix in (("walBytes", "-wal"), ("shmBytes", "-shm")):
            scrubbed = Path(str(self.path) + suffix)
            try:
                counts[key] = scrubbed.stat().st_size
            except FileNotFoundError:
                counts[key] = 0
        with self.tx(False) as db:
            return {**counts, "counts": dict(db.execute("SELECT id,count FROM diagnostics")),
                    "replayFloor": int(self.meta(db, "replayFloor")),
                    "pending": db.execute("SELECT COUNT(*) FROM pending").fetchone()[0],
                    "sqliteBytes": db.execute("PRAGMA page_count").fetchone()[0] *
                    db.execute("PRAGMA page_size").fetchone()[0],
                    "sqliteLimitBytes": self.disk_bytes,
                    "freePages": db.execute("PRAGMA freelist_count").fetchone()[0]}

    @staticmethod
    def remember(db, event):
        db.execute("INSERT OR IGNORE INTO seen(id,event_time) VALUES (?,?)",
                   (event["eventId"], event["time"]))

    def drop_pending(self, db, rows, reason):
        for row in rows:
            event = json.loads(row[1])
            self.remember(db, event)
            db.execute("DELETE FROM pending WHERE id=?", (row[0],))
            self.diagnose(db, reason)

    def ingest(self, db, raw, provider, source, origin="live", confidence="reported", *, log_record=False,
               trusted_order=False, display=False, hook=False, continuation=False, unproven_order=False):
        event = normalize(raw, self.host, provider, source, origin, confidence, display=display)
        if source != "managed" and provider in ("codex", "claude") and self.managed_native(
                db, provider, event["sessionId"], event["turnId"], event["time"]):
            return None
        if event["time"] <= int(self.meta(db, "replayFloor")):
            return None
        if not log_record and event["time"] > clock() + 300_000:
            raise ValueError("event time outside admission window")
        event_id, kind = event["eventId"], event["type"]
        event["_log"] = log_record
        if hook:
            event["orderBasis"] = "requestIdentity"
        event["_trustedOrder"] = trusted_order
        event["_continuation"] = continuation
        event["_unprovenOrder"] = unproven_order
        duplicate = db.execute("SELECT native_tool FROM seen WHERE id=?", (event_id,)).fetchone()
        if duplicate and not (provider == "claude" and kind.startswith("tool.")):
            return None
        if kind in SESSION_EVENTS:
            old = db.execute("SELECT body FROM sessions WHERE id=?", (event["sessionKey"],)).fetchone()
            self.remember(db, event)
            if old and json.loads(old[0])["sourceOrder"] >= event["sourceOrder"]:
                return None
            session = {key: event[key] for key in ("sessionKey", "sessionId", "provider", "sourceOrder")}
            session.update(state=kind.split(".")[1], data=event["data"])
            db.execute("INSERT OR REPLACE INTO sessions VALUES (?,?,?)",
                       (event["sessionKey"], event["time"], encode(session)))
            event.pop("_log", None)
            event.pop("_trustedOrder", None)
            event.pop("_continuation", None)
            event.pop("_unprovenOrder", None)
            return self.publish(db, {"type": kind, "event": event})
        task_id = event["taskId"]
        old = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
        if not old and db.execute("SELECT 1 FROM publishers_history WHERE task=?", (task_id,)).fetchone():
            self.remember(db, event)
            return None
        if not old and kind != "task.started":
            if db.execute("SELECT 1 FROM pending WHERE id=?", (event_id,)).fetchone():
                return None
            if db.execute("SELECT COUNT(*) FROM pending").fetchone()[0] >= MAX_PENDING:
                self.drop_pending(db, db.execute("SELECT id,body FROM pending ORDER BY received,id LIMIT 1"),
                                  "pendingEvicted")
            event["_pendingBoot"] = self.meta(db, "boot")
            db.execute("INSERT INTO pending(id,task,body,received) VALUES (?,?,?,?)",
                       (event_id, task_id, encode(event), clock()))
            return None
        if duplicate and (not log_record or duplicate["native_tool"]):
            # An independently observed Hook can fill display fields, but cannot
            # replay execution or the waiting lifecycle.
            if hook and old:
                return self.enrich_tool(db, event, old)
            return None
        seq = self.apply_task(db, event, old, duplicate_tool=bool(duplicate))
        self.remember(db, event)
        if provider == "claude" and log_record and kind.startswith("tool."):
            db.execute("UPDATE seen SET native_tool=1 WHERE id=?", (event_id,))
        if not old:
            staged = db.execute("""SELECT body FROM pending WHERE task=?
                                   ORDER BY json_extract(body,'$.sourceOrder'),id""", (task_id,)).fetchall()
            db.execute("DELETE FROM pending WHERE task=?", (task_id,))
            for row in staged:
                self.record_resolution(db, json.loads(row[0]), event["sourceOrder"])
            for row in staged:
                next_event = json.loads(row[0])
                boot = next_event.pop("_pendingBoot", None)
                if boot != self.meta(db, "boot") and next_event["origin"] == "live":
                    next_event["origin"] = "recovered"
                current = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
                native_tool = next_event.get("_log") and next_event["provider"] == "claude" and next_event["type"].startswith("tool.")
                seq = self.apply_task(db, next_event, current) or seq
                self.remember(db, next_event)
                if native_tool:
                    db.execute("UPDATE seen SET native_tool=1 WHERE id=?", (next_event["eventId"],))
        return seq

    @staticmethod
    def managed_native(db, provider, session, turn, timestamp):
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='managed_turns'").fetchone():
            return False
        if provider == "codex":
            if turn and db.execute("SELECT 1 FROM managed_turns WHERE provider=? AND native=? AND turn=?",
                                   (provider, session, turn)).fetchone():
                return True
            ambiguous = db.execute("""SELECT 1 FROM managed_jobs j JOIN managed_sessions s ON s.id=j.session
                WHERE s.native=? AND j.provider='codex' AND j.state='starting' AND j.turn IS NULL AND j.started<=?""",
                (session, timestamp)).fetchone()
        else:
            ambiguous = db.execute("""SELECT 1 FROM managed_turns WHERE provider=? AND native=? AND started<=?
                AND (ended IS NULL OR ended>=?)""", (provider, session, timestamp, timestamp)).fetchone()
        if ambiguous:
            Store.diagnose(db, "managedNativeCoverageGap")
        return bool(ambiguous)

    @staticmethod
    def claude_turn(db, session, ref):
        row = db.execute("SELECT turn FROM claude_refs WHERE session=? AND ref=?", (session, ref)).fetchone()
        return row[0] if row else None

    def claude_link(self, db, session, ref, turn):
        db.execute("""INSERT INTO claude_refs VALUES (?,?,?,?) ON CONFLICT(session,ref) DO UPDATE SET
                      turn=CASE WHEN turn=excluded.turn THEN turn ELSE NULL END,touched=excluded.touched""",
                   (session, ref, turn, clock()))

    def claude_hook(self, db, raw, display):
        if set(raw) != {"sessionId", "promptId", "callId", "type", "data"}:
            raise ValueError("invalid hook envelope")
        session = identifier(raw["sessionId"])
        if self.managed_native(db, "claude", session, None, clock()):
            return None
        prompt, call, kind = raw["promptId"], raw["callId"], raw["type"]
        if prompt is not None:
            identifier(prompt)
        if call is not None:
            identifier(call)
        if kind not in {"session.started", "session.ended", "task.completed", "task.failed",
                        "tool.started", "tool.completed", "approval.requested", "approval.resolved", "task.updated"}:
            raise ValueError("invalid hook type")
        data = raw["data"]
        if not isinstance(data, dict) or data.get("callId") != call:
            raise ValueError("invalid hook correlation")
        now = clock()
        identity = stable(session, prompt, call, kind, now if kind.startswith("session.") else None)
        if kind.startswith("session."):
            return self.ingest(db, {"version": VERSION, "id": identity, "type": kind, "sessionId": session,
                                   "order": now * 1024, "time": now},
                               "claude", "claude", confidence="observed")
        if not (call or prompt):
            self.diagnose(db, "hookUnlinked")
            return None
        # Validate and project before storing a pending Hook.
        pseudo = {"version": VERSION, "id": identity, "type": kind, "sessionId": session,
                  "turnId": "unlinked", "order": now * 1024, "time": now, "data": data}
        raw = dict(raw, data=normalize(pseudo, self.host, "claude", "claude", display=display)["data"],
                   _boot=self.meta(db, "boot"))
        if db.execute("SELECT COUNT(*) FROM claude_hooks").fetchone()[0] >= 512:
            db.execute("DELETE FROM claude_hooks WHERE id=(SELECT id FROM claude_hooks ORDER BY received,id LIMIT 1)")
            self.diagnose(db, "hookEvicted")
        db.execute("INSERT OR IGNORE INTO claude_hooks VALUES (?,?,?,?)", (identity, session, now, encode(raw)))
        return self.resolve_claude_hooks(db, session, display)

    def resolve_claude_hooks(self, db, session, display):
        seq = None
        for item in db.execute("SELECT * FROM claude_hooks WHERE session=? ORDER BY received,id LIMIT 64",
                               (session,)).fetchall():
            raw = json.loads(item["body"])
            call, prompt, kind = raw["callId"], raw["promptId"], raw["type"]
            by_call = self.claude_turn(db, session, "call:" + call) if call else None
            by_prompt = self.claude_turn(db, session, "prompt:" + prompt) if prompt else None
            if by_call and by_prompt and by_call != by_prompt:
                db.execute("DELETE FROM claude_hooks WHERE id=?", (item["id"],))
                self.diagnose(db, "hookAmbiguous")
                continue
            turn = by_call or by_prompt
            if not turn:
                continue
            if by_call and prompt:
                self.claude_link(db, session, "prompt:" + prompt, by_call)
            task_id = stable(self.host, "claude", "claude", session, turn, turn)
            row = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
            if row is None:
                continue
            task = json.loads(row[0])
            db.execute("DELETE FROM claude_hooks WHERE id=?", (item["id"],))
            if kind == "approval.requested" and call:
                completed = stable(self.host, "claude", "claude", stable(session, call, "tool.completed"))
                if db.execute("SELECT 1 FROM seen WHERE id=?", (completed,)).fetchone():
                    continue
            native = (call if kind.startswith(("tool.", "approval.")) else
                      turn if kind in TERMINAL_EVENT_TYPES else prompt)
            event_id = stable(session, native or item["id"], kind)
            if kind.startswith("approval."):
                event_id = stable(session, turn, native or item["id"], kind)
            raw_event = {"version": VERSION, "type": kind, "sessionId": session, "turnId": turn,
                         "id": event_id, "time": item["received"],
                         "order": task["startedOrder"] + 1,
                         "data": raw["data"]}
            origin = ("live" if raw.get("_boot") == self.meta(db, "boot")
                      and item["received"] >= clock() - ACTIVE_AGE else "recovered")
            seq = self.ingest(db, raw_event, "claude", "claude", origin,
                              confidence="observed", display=display, hook=True) or seq
        return seq

    def enrich_tool(self, db, event, old):
        for field in ("_log", "_trustedOrder", "_continuation", "_unprovenOrder"):
            event.pop(field, None)
        task = json.loads(old[0])
        data = event["data"]
        observed = next((entry for entry in task.get("activity", []) if entry.get("type") == event["type"]
                         and entry.get("callId") == data.get("callId")), None)
        if observed is None:
            return None
        additions = {key: val for key, val in data.items() if val is not None and (
            observed.get(key) is None or key == "error" and val and not observed.get(key)
        )}
        if not additions:
            return None
        observed.update(additions)
        if (kind := data.get("tool")) and not task.get("action") and task.get("actionCallId") == data.get("callId"):
            task["action"] = kind
        if observed.get("fileId") and ("fileId" in additions or "fileLabel" in additions):
            file = {"id": observed["fileId"], "access": observed["fileAccess"]}
            if observed.get("fileLabel"):
                file["label"] = observed["fileLabel"]
            task["files"] = ([item for item in task["files"] if item["id"] != file["id"]] + [file])[-12:]
        db.execute("UPDATE tasks SET body=? WHERE id=?", (encode(task), event["taskId"]))
        return self.task_frame(db, event, task)

    @staticmethod
    def receipt_bits(db, task, call, kind):
        row = db.execute("SELECT bits FROM request_receipt_filters WHERE task=?", (task,)).fetchone()
        bits = bytearray(row[0] if row else bytes(RECEIPT_FILTER_BYTES))
        signature = bytes.fromhex(stable(task, call, kind))
        positions = [int.from_bytes(signature[i:i + 4], "big") % (len(bits) * 8) for i in range(0, 16, 4)]
        return bits, positions

    def record_resolution(self, db, event, started_order, requests=()):
        call = event["data"].get("callId")
        kind = resolved_kind(event, requests)
        if not call or not kind or event["sourceOrder"] <= started_order:
            return
        task = event["taskId"]
        if db.execute("SELECT 1 FROM request_receipts WHERE task=? AND request=? AND kind=?",
                      (task, call, kind)).fetchone():
            return
        exact = db.execute("SELECT COUNT(*) FROM request_receipts WHERE task=? AND legacy=0", (task,)).fetchone()[0]
        if exact < MAX_REQUEST_RECEIPTS:
            db.execute("INSERT INTO request_receipts(task,request,kind,legacy) VALUES (?,?,?,0)", (task, call, kind))
            return
        bits, positions = self.receipt_bits(db, task, call, kind)
        if all(bits[pos // 8] & (1 << (pos % 8)) for pos in positions):
            return
        for pos in positions:
            bits[pos // 8] |= 1 << (pos % 8)
        db.execute("INSERT OR REPLACE INTO request_receipt_filters VALUES (?,?)", (task, bytes(bits)))
        self.diagnose(db, "requestReceiptCompacted")

    def mark_request_uncertain(self, db, event, previous, reason):
        self.diagnose(db, reason)
        task = dict(previous, requestsOverflow=True)
        db.execute("UPDATE tasks SET body=? WHERE id=?", (encode(task), event["taskId"]))
        return self.task_frame(db, event, task)

    def apply_task(self, db, event, old, *, duplicate_tool=False):
        task_id, origin, kind = event["taskId"], event["origin"], event["type"]
        previous = json.loads(old[0]) if old else None
        trusted_order = event.pop("_trustedOrder", False)
        if duplicate_tool and origin != "live":
            trusted_order = False
        continuation = event.pop("_continuation", False)
        unproven_order = event.pop("_unprovenOrder", False)
        if event.pop("_log", False) and previous and event["time"] >= previous.get("logTime", previous["updatedAt"]):
            # Within a native turn, advance equal timestamp records in committed order.
            # Replayed IDs are filtered before allocating a new order.
            typed_continuation = continuation and (
                kind in TERMINAL_EVENT_TYPES or kind in {"tool.started", "tool.completed"} or
                kind == "plan.updated" and previous.get("planOrder") is None or
                kind == "usage.updated" and event["data"].get("sessionCounter") and
                event["data"]["tokens"] >= previous.get("sessionCounterLast", 0)
            )
            if event["time"] == previous.get("logTime"):
                if trusted_order or typed_continuation:
                    event["sourceOrder"] = max(event["sourceOrder"], previous["sourceOrder"] + 1)
                elif unproven_order:
                    limit = {"usage.updated": previous.get("usageOrder", previous["sourceOrder"]),
                             "plan.updated": previous.get("planOrder", previous["sourceOrder"])}
                    event["sourceOrder"] = min(event["sourceOrder"], limit.get(kind, previous["sourceOrder"]))
            event["logTime"] = event["time"]
        elif previous is None and event["confidence"] == "observed":
            event["logTime"] = event["time"]
        if previous and previous["endedAt"] is None:
            if not duplicate_tool or event["data"].get("requestKind") is not None:
                self.record_resolution(db, event, previous["startedOrder"], previous.get("requests", ()))
            call, waiting = event["data"].get("callId"), requested_kind(event)
            if call and waiting:
                receipt = db.execute("SELECT legacy FROM request_receipts WHERE task=? AND request=? AND kind=?",
                                     (task_id, call, waiting)).fetchone()
                if receipt is not None and not receipt["legacy"]:
                    return None
                if receipt is not None:
                    return self.mark_request_uncertain(db, event, previous, "legacyRequestReceiptUncertain")
                if db.execute("SELECT 1 FROM request_receipt_filters WHERE task=?", (task_id,)).fetchone():
                    bits, positions = self.receipt_bits(db, task_id, call, waiting)
                    if all(bits[pos // 8] & (1 << (pos % 8)) for pos in positions):
                        return self.mark_request_uncertain(db, event, previous, "requestReceiptUncertain")
        if duplicate_tool and previous:
            known = next((item for item in previous["activity"] if item["type"] == kind and
                          item.get("callId") == event["data"].get("callId")), {})
            data = event["data"]
            for field in ("tool", "fileId", "fileAccess", "fileLabel"):
                if data.get(field) is None and known.get(field) is not None:
                    data[field] = known[field]
        completed_tool = False
        if kind == "tool.started" and event["provider"] == "claude" and event["data"].get("callId"):
            completed = stable(self.host, "claude", "claude",
                               stable(event["sessionId"], event["data"]["callId"], "tool.completed"))
            completed_tool = bool(db.execute("SELECT 1 FROM seen WHERE id=?", (completed,)).fetchone())
        task = reduce_task(previous, event, self.meta(db, "boot"), duplicate_tool=duplicate_tool,
                           completed_tool=completed_tool)
        if task is None:
            return None
        db.execute("""INSERT INTO tasks VALUES (?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                   project=excluded.project,state=excluded.state,ended=excluded.ended,body=excluded.body""",
                   (task_id, event["provider"], task["projectId"], task["state"], task["startedAt"],
                    task["endedAt"], encode(task)))
        ts = clock()
        if task["endedAt"] is not None:
            if previous and previous["endedAt"] is None:
                db.execute("DELETE FROM request_receipts WHERE task=?", (task_id,))
                db.execute("DELETE FROM request_receipt_filters WHERE task=?", (task_id,))
            db.execute("DELETE FROM active_tasks WHERE task=?", (task_id,))
        elif origin == "live" and not completed_tool and (not duplicate_tool or
                previous is not None and event["sourceOrder"] > previous["sourceOrder"]) and (event.get("orderBasis") != "requestIdentity"
                                     or kind in {"approval.requested", "task.updated"}):
            self.expire_activity(db, ts)
            if not self.recent_at(db, task_id):
                rows = self.recent_rows(db)
                if len(rows) >= MAX_ACTIVE:
                    stale_waits = [r for r in rows if r[2] and r[3]]
                    candidates = [r for r in rows if not (r[2] and r[3])] if len(stale_waits) <= MAX_STALE_WAITS else list(rows)
                    victim = min(candidates or rows, key=lambda r: (not r[2], r[3], r[1], r[0]))
                    self.remove_active(db, victim[0])
                    self.diagnose(db, "activeEvicted")
            db.execute("INSERT OR REPLACE INTO active_tasks(task,observed,stale) VALUES (?,?,0)", (task_id, ts))

        alert = None
        old_requests = {request_key(r) for r in (previous or {}).get("requests", [])}
        request = next((r for r in task.get("requests", []) if request_key(r) not in old_requests), None)
        terminal = task["state"] in TERMINAL and (previous or {}).get("state") != task["state"]
        if task.get("requestsOverflow") and not (previous or {}).get("requestsOverflow"):
            self.diagnose(db, "requestsOverflow")
        if origin == "live" and (request or terminal):
            alert = self.add_alert(db, event, task, request, ts)
        return self.task_frame(db, event, task, alert)

    def task_frame(self, db, event, task, alert=None):
        recent = self.recent_at(db, task["taskId"])
        return self.publish(db, {"type": event["type"], "event": event,
                                 "task": self.visible_task(task, recent),
                                 "active": recent is not None, "alert": alert, **self.alert_status(db)})

    def remove_active(self, db, task):
        db.execute("DELETE FROM active_tasks WHERE task=?", (task,))
        self.publish(db, {"type": "task.removed", "taskId": task, **self.alert_status(db)})

    @staticmethod
    def recent_rows(db):
        return db.execute("""SELECT a.task,a.observed,a.stale,
            COALESCE(json_array_length(t.body,'$.requests'),0)>0 OR
            json_extract(t.body,'$.wait') IS NOT NULL
            FROM active_tasks a JOIN tasks t ON t.id=a.task""").fetchall()

    def expire_activity(self, db, now):
        if getattr(self, "managed_enabled", False):
            live = db.execute("""SELECT DISTINCT j.observation FROM managed_requests r
                JOIN managed_jobs j ON j.id=r.task AND j.generation=r.generation
                JOIN active_tasks a ON a.task=j.observation WHERE j.ended IS NULL AND r.expires>?
                AND r.state IN ('pending','dispatching') AND a.observed<=?""", (now, now - 45_000)).fetchall()
            for row in live:
                self.touch_observation(db, row[0], now)
        for task, observed, stale, waiting in self.recent_rows(db):
            age = max(0, now - observed)
            if age >= (WAIT_AGE if waiting else RECENT_AGE):
                self.remove_active(db, task)
            elif not stale and age >= ACTIVE_AGE:
                db.execute("UPDATE active_tasks SET stale=1 WHERE task=?", (task,))
                row = db.execute("SELECT body FROM tasks WHERE id=?", (task,)).fetchone()
                self.publish(db, {"type": "task.observation",
                                  "task": self.visible_task(json.loads(row[0]), (observed, 1))})

    def touch_observation(self, db, task, now, running_evidence=False):
        row = db.execute("SELECT body FROM tasks WHERE id=? AND ended IS NULL", (task,)).fetchone()
        if row and db.execute("UPDATE active_tasks SET observed=?,stale=0 WHERE task=?", (now, task)).rowcount:
            value = json.loads(row[0])
            if running_evidence and value["state"] == "UNKNOWN":
                value["state"] = "WORKING"
                db.execute("UPDATE tasks SET state='WORKING',body=? WHERE id=?", (encode(value), task))
            self.publish(db, {"type": "task.observation", "task": self.visible_task(value, (now, 0))})

    def withdraw_managed_request(self, db, task, request, timestamp=None):
        row = db.execute("SELECT body FROM tasks WHERE id=? AND ended IS NULL", (task,)).fetchone()
        if not row:
            return
        value = json.loads(row[0])
        requests = [item for item in value.get("requests", ()) if item["requestId"] != request]
        if len(requests) == len(value.get("requests", ())):
            return
        value["requests"] = requests
        recent = self.recent_at(db, task)
        if value.get("waitCallId") == request:
            next_request = requests[0] if requests else {}
            value.update(wait=next_request.get("kind"), waitCallId=next_request.get("requestId"))
        if not requests and value["state"] == "WAITING_USER":
            value["state"] = "UNKNOWN"
        if not requests:
            value.update(wait=None, waitCallId=None)
            # An unverified withdrawal contributes only the observed portion.
            boundary = timestamp if timestamp is not None else (
                recent[0] if recent is not None else value.get("observedAt") or value["updatedAt"])
            account_wait(value, boundary, partial=timestamp is None or value.get("requestsOverflow", False))
        db.execute("UPDATE tasks SET body=?,state=? WHERE id=?", (encode(value), value["state"], task))
        if recent:
            self.publish(db, {"type": "task.observation", "task": self.visible_task(value, recent)})

    @staticmethod
    def recent_at(db, task):
        return db.execute("SELECT observed,stale FROM active_tasks WHERE task=?", (task,)).fetchone()

    def sweep_activity(self):
        with self.tx() as db:
            self.expire_activity(db, clock())

    def add_alert(self, db, event, task, request, now):
        priority = request is not None or task["state"] == "FAILED"
        count = db.execute("SELECT COUNT(*) FROM alerts").fetchone()[0]
        normal = "json_extract(a.body,'$.kind') IN ('COMPLETED','CANCELLED')"
        active_request = f"""EXISTS(SELECT 1 FROM tasks t,json_each(t.body,'$.requests') r
                            WHERE t.id=a.task AND t.id IN (SELECT task FROM active_tasks)
                            AND {ALERT_REQUEST_MATCH} AND t.ended IS NULL)"""
        ordinary = db.execute(f"SELECT COUNT(*) FROM alerts a WHERE {normal}").fetchone()[0]
        request_id = request["requestId"] if request else None
        identity = stable(task["taskId"], "wait", request["kind"], request_id) if request else stable(event["eventId"], "alert")
        if db.execute("SELECT 1 FROM alerts WHERE id=?", (identity,)).fetchone():
            return None
        if count >= MAX_ALERTS or (not priority and ordinary >= MAX_NORMAL_ALERTS):
            if priority:
                predicate = f"({normal}) OR NOT ({active_request})"
                order = f"CASE WHEN ({normal}) THEN 0 ELSE 1 END,a.created,a.id"
            else:
                predicate, order = normal, "a.created,a.id"
            victim = db.execute(f"SELECT a.id FROM alerts a WHERE {predicate} ORDER BY {order} LIMIT 1").fetchone()
            self.diagnose(db, "alertsDisplaced" if victim else "alertsDropped")
            if not victim:
                return None
            self.remove_alert(db, victim[0])
        alert = {"id": identity, "taskId": task["taskId"], "kind": request["kind"] if request else task["state"],
                 "requestId": request_id, "time": now, "acknowledged": False, "provider": task["provider"]}
        inserted = db.execute("INSERT OR IGNORE INTO alerts VALUES (?,?,?,?)",
                              (identity, task["taskId"], now, encode(alert)))
        return alert if inserted.rowcount else None

    def remove_alert(self, db, alert):
        db.execute("DELETE FROM alerts WHERE id=?", (alert,))
        self.publish(db, {"type": "alert.removed", "alertId": alert, **self.alert_status(db)})

    @staticmethod
    def alert_status(db):
        count, protected = db.execute(f"""SELECT COUNT(*),COUNT(CASE WHEN EXISTS(
            SELECT 1 FROM active_tasks l JOIN tasks t ON t.id=l.task,json_each(t.body,'$.requests') r
            WHERE t.id=a.task AND {ALERT_REQUEST_MATCH}
        ) THEN 1 END) FROM alerts a""").fetchone()
        gaps = db.execute(f"""SELECT COUNT(*) FROM active_tasks l JOIN tasks t ON t.id=l.task,
            json_each(t.body,'$.requests') r
            WHERE json_extract(r.value,'$.alertEligible')=1 AND NOT EXISTS(
                SELECT 1 FROM alerts a WHERE a.task=t.id AND
                {ALERT_REQUEST_MATCH})
        """).fetchone()[0]
        return {"alertsOverflow": gaps > 0, "alertCoverageGaps": gaps,
                "alertCapacityPressure": count >= MAX_ALERTS and protected >= MAX_ALERTS}

    def visible_task(self, task, recent=None):
        task = task.copy()
        observed = recent[0] if recent else task.get("observedAt")
        fresh = recent is not None and not recent[1] and clock() - recent[0] < ACTIVE_AGE
        task["observation"] = ("TERMINAL" if task["endedAt"] is not None else
                               "ACTIVE" if fresh else
                               "STALE" if recent or observed or task.get("fresh") else "HISTORICAL")
        task["fresh"] = fresh
        task["observedAt"] = observed
        task.pop("boot", None)
        task.pop("resolvedRequests", None)
        task.pop("tokenCounterBase", None)
        task.pop("sessionCounterLast", None)
        task.pop("sessionCounterBroken", None)
        task.pop("actionCallId", None)
        if not self.public_labels:
            for field in ("projectLabel", "taskTitle", "actionLabel", "resultSummary"):
                task.pop(field, None)
            for field in ("plan", "files", "activity"):
                if task.get(field) is not None:
                    task[field] = [{k: v for k, v in item.items() if k not in ("title", "label", "fileLabel")}
                                   for item in task[field]]
        provider_label = {"codex": "Codex", "claude": "Claude Code", "antigravity": "Antigravity"}
        task.setdefault("taskTitle", provider_label.get(task["provider"], "Agent") + " task")
        task.setdefault("actionLabel", task.get("action"))
        if task["endedAt"] is not None:
            task.setdefault("resultSummary", {"COMPLETED": "Agent turn ended", "FAILED": "Agent reported failure",
                                             "CANCELLED": "Agent turn cancelled"}[task["state"]])
        task.setdefault("phase", {"THINKING": "reasoning", "WORKING": "execution",
                                  "WAITING_USER": "waiting"}.get(task["state"]))
        return task

    def status(self, provider, status, capabilities):
        value = {"id": provider, "state": status, "capabilities": capabilities}
        with self.tx() as db:
            prior = db.execute("SELECT body FROM providers WHERE id=?", (provider,)).fetchone()
            if prior and json.loads(prior[0]) == value:
                return
            db.execute("INSERT OR REPLACE INTO providers VALUES (?,?)", (provider, encode(value)))
            self.publish(db, {"type": "host.status", "provider": value})

    def snapshot(self, client):
        with self.tx(False) as db:
            managed = {}
            if getattr(self, "managed_enabled", False):
                from .managed import queue_count
                managed["managedQueued"] = queue_count(db, client)
                if getattr(self, "public_queue_count", False):
                    managed["hostQueued"] = db.execute(
                        "SELECT COUNT(*) FROM managed_jobs WHERE state IN ('queued','resource','dependency')"
                    ).fetchone()[0]
            return {"version": VERSION, "hostId": self.host, "epoch": self.meta(db, "epoch"),
                    "cursor": self.head(db), **managed, "tasks": [
                        self.visible_task(json.loads(row[0]), (row[1], row[2]))
                        for row in db.execute("""SELECT tasks.body,active_tasks.observed,active_tasks.stale
                            FROM active_tasks JOIN tasks ON tasks.id=active_tasks.task ORDER BY tasks.id""")
                    ], "providers": [json.loads(row[0]) for row in db.execute("SELECT body FROM providers ORDER BY id")],
                    "alerts": self.alerts(db, client), **self.alert_status(db), "referenceTime": clock(),
                    "recentResults": [self.visible_task(json.loads(row[0])) for row in db.execute(
                        "SELECT body FROM tasks WHERE ended>=? ORDER BY ended DESC,id LIMIT 16", (clock() - DAY,))]}

    def batch(self, epoch, cursor, client):
        with self.tx(False) as db:
            if not db.execute("SELECT 1 FROM clients WHERE id=?", (client,)).fetchone():
                return "revoked", cursor, []
            head = self.head(db)
            minimum = db.execute("SELECT MIN(seq) FROM stream").fetchone()[0] or 1
            if epoch != self.meta(db, "epoch") or not minimum - 1 <= cursor <= head:
                return "reset", head, []
            frames = []
            for seq, record in db.execute("SELECT seq,body FROM stream WHERE seq>? ORDER BY seq LIMIT 32", (cursor,)):
                audience, body = json.loads(record)
                if audience is not None and audience != client:
                    body = {"version": VERSION, "hostId": self.host, "epoch": epoch, "type": "cursor"}
                frames.append({"seq": seq, **body})
            return "ok", head, frames

    @staticmethod
    def alerts(db, client):
        return [dict(json.loads(row[0]), acknowledged=bool(row[1]), provider=row[2]) for row in db.execute("""
            SELECT a.body, ack.time, COALESCE(json_extract(a.body,'$.provider'), t.provider)
            FROM alerts a LEFT JOIN acknowledgements ack ON a.id=ack.alert AND ack.client=?
            LEFT JOIN tasks t ON a.task=t.id ORDER BY a.created,a.id""", (client,))]

    def acknowledge(self, client, alert):
        with self.tx() as db:
            if not db.execute("SELECT 1 FROM clients WHERE id=? AND ack=1", (client,)).fetchone():
                return False
            if not db.execute("SELECT 1 FROM alerts WHERE id=?", (alert,)).fetchone():
                return False
            if db.execute("INSERT OR IGNORE INTO acknowledgements VALUES (?,?,?)",
                          (alert, client, clock())).rowcount:
                self.publish(db, {"type": "alert.acknowledged", "alertId": alert}, client)
            return True

    def open_pairing(self, ack=False):
        code = secrets.token_urlsafe(18)
        with self.tx() as db:
            db.execute("DELETE FROM pairing")
            db.execute("INSERT INTO pairing VALUES (?,?,5,?)", (digest(code), clock() + 300_000, int(ack)))
        return code

    def pair(self, code, label):
        with self.tx() as db:
            entry = db.execute("SELECT * FROM pairing WHERE expiry>? AND attempts>0", (clock(),)).fetchone()
            if entry is None:
                return None
            if not secrets.compare_digest(entry["digest"], digest(code)):
                db.execute("UPDATE pairing SET attempts=attempts-1")
                return None
            if db.execute("SELECT COUNT(*) FROM clients").fetchone()[0] >= 32:
                raise BudgetError("client budget")
            client, token = str(uuid4()), secrets.token_urlsafe(32)
            db.execute("INSERT INTO clients VALUES (?,?,?,?)", (client, digest(token), label, entry["ack"]))
            db.execute("DELETE FROM pairing")
            return {"version": VERSION, "hostId": self.host, "clientId": client, "token": token,
                    "scopes": ["observe", "acknowledge"] if entry["ack"] else ["observe"]}

    def auth(self, token, publisher=False):
        if not token or len(token) > 128:
            return None
        with self.tx(False) as db:
            table = "publishers" if publisher else "clients"
            return db.execute(f"SELECT id FROM {table} WHERE token=?", (digest(token),)).fetchone()

    def publisher(self, source):
        token = secrets.token_urlsafe(32)
        with self.tx() as db:
            db.execute("INSERT OR REPLACE INTO publishers VALUES (?,?)", (source, digest(token)))
        return token

    def prune(self, days):
        now = clock()
        cutoff = now - days * DAY
        with self.tx() as db:
            self.expire_activity(db, now)
            floor = max(cutoff, int(self.meta(db, "replayFloor")))
            db.execute("UPDATE meta SET value=? WHERE key='replayFloor'", (str(floor),))
            expired = db.execute("""SELECT id,body FROM pending WHERE received<=?
                                    OR json_extract(body,'$.time')<=? LIMIT 256""",
                                 (now - PENDING_AGE, floor)).fetchall()
            self.drop_pending(db, expired, "pendingExpired")
            deleted_hooks = db.execute("DELETE FROM claude_hooks WHERE received<?", (now - PENDING_AGE,)).rowcount
            if deleted_hooks:
                db.execute("""INSERT INTO diagnostics VALUES ('hookExpired',?)
                              ON CONFLICT(id) DO UPDATE SET count=count+excluded.count""", (deleted_hooks,))
            db.execute("DELETE FROM claude_refs WHERE rowid IN "
                       "(SELECT rowid FROM claude_refs WHERE touched<? LIMIT 2048)", (floor,))
            for row in db.execute(f"""SELECT a.id FROM alerts a WHERE a.created<?
                AND NOT EXISTS(SELECT 1 FROM tasks t,json_each(t.body,'$.requests') r WHERE t.id=a.task
                    AND t.ended IS NULL AND {ALERT_REQUEST_MATCH}
                    AND json_extract(t.body,'$.updatedAt')>?) LIMIT 128""", (cutoff, cutoff)).fetchall():
                self.remove_alert(db, row[0])
            rows = db.execute("""SELECT id,body FROM tasks WHERE (
                       ended<=? OR (ended IS NULL AND json_extract(body,'$.updatedAt')<=?))
                AND NOT EXISTS(SELECT 1 FROM active_tasks WHERE task=tasks.id)
                AND NOT EXISTS(SELECT 1 FROM alerts WHERE task=tasks.id) LIMIT 256""", (cutoff, cutoff)).fetchall()
            db.executemany("INSERT OR IGNORE INTO publishers_history(task,source_order,retired) VALUES (?,?,?)",
                           [(r[0], json.loads(r[1])["sourceOrder"], cutoff) for r in rows])
            db.executemany("DELETE FROM tasks WHERE id=?", [(r[0],) for r in rows])
            db.execute("DELETE FROM sessions WHERE id IN (SELECT id FROM sessions WHERE updated<=? LIMIT 256)", (cutoff,))
            for table, column in (("seen", "event_time"), ("publishers_history", "retired"), ("sources", "touched")):
                db.execute(f"DELETE FROM {table} WHERE rowid IN "
                           f"(SELECT rowid FROM {table} WHERE {column}<? LIMIT 2048)", (floor,))

    def page(self, filters, limit, before):
        terms, params = [], []
        for key, column, op in (("provider", "provider", "="), ("project", "project", "="),
                                ("state", "state", "="), ("start", "started", ">="), ("end", "started", "<")):
            if filters.get(key) is not None:
                terms.append(f"{column}{op}?")
                params.append(filters[key])
        if before:
            terms.append("(started,id)<(?,?)")
            params.extend(before)
        sql = "SELECT body FROM tasks" + (" WHERE " + " AND ".join(terms) if terms else "")
        with self.tx(False) as db:
            results = [self.visible_task(json.loads(r[0]), self.recent_at(db, r[1]))
                       for r in db.execute(sql.replace("SELECT body", "SELECT body,id", 1) + " ORDER BY started DESC,id DESC LIMIT ?", (*params, limit + 1))]
        return results


def statistics_range(period, zone):
    now = datetime.now(ZoneInfo(zone))
    start = now.replace(hour=0, minute=0, second=0, microsecond=0)
    if period == "week":
        start -= timedelta(days=start.weekday())
    if period == "month":
        start = start.replace(day=1)
    return int(start.timestamp() * 1000), int(now.astimezone(timezone.utc).timestamp() * 1000) + 1


def statistics(db, start, end):
    sql = """SELECT provider, project, COUNT(*) executions,
        COUNT(CASE WHEN json_extract(body,'$.managed')=1 THEN 1 END) managedExecutions,
        SUM(CASE WHEN json_extract(body,'$.managed')=1 THEN CAST(json_extract(body,'$.tokens') AS REAL) END) managedTokens,
        COUNT(ended) ended, COUNT(CASE WHEN state='FAILED' THEN 1 END) failed,
        COUNT(CASE WHEN state='CANCELLED' THEN 1 END) cancelled,
        COUNT(CASE WHEN tasks.id IN (SELECT task FROM active_tasks WHERE stale=0 AND observed>?) THEN 1 END) active,
        COUNT(CASE WHEN tasks.id IN (SELECT task FROM active_tasks WHERE stale=0 AND observed>?) THEN 1 END) observedActive,
        COUNT(CASE WHEN ended IS NULL AND tasks.id NOT IN
                  (SELECT task FROM active_tasks WHERE stale=0 AND observed>?) THEN 1 END) unknownOutcome,
        SUM(ended-started) executionMs, COUNT(ended) executionSamples,
        SUM(json_extract(body,'$.waitingMs')) waitingMs, COUNT(json_extract(body,'$.waitingMs')) waitingSamples,
        COUNT(CASE WHEN json_extract(body,'$.waitingPartial')=1 THEN 1 END) partialWaitingSamples,
        SUM(CAST(json_extract(body,'$.tokens') AS REAL)) tokens, COUNT(json_extract(body,'$.tokens')) tokenSamples,
        COUNT(CASE WHEN json_extract(body,'$.tokensPartial')=1 THEN 1 END) partialTokenSamples,
        SUM(json_extract(body,'$.toolCalls')) toolCalls, COUNT(json_extract(body,'$.toolCalls')) toolSamples
        FROM tasks WHERE started>=? AND started<?"""
    now = clock()
    params = (now - ACTIVE_AGE, now - ACTIVE_AGE, now - ACTIVE_AGE, start, end)
    total = dict(db.execute(sql, params).fetchone())
    groups = [dict(row) for row in db.execute(
        sql + " GROUP BY provider,project ORDER BY COUNT(*) DESC,provider,project LIMIT 101", params)]
    ended = db.execute("""SELECT COUNT(*) AS endedInRange,
        COUNT(CASE WHEN state='FAILED' THEN 1 END) AS failedInRange
        FROM tasks WHERE ended>=? AND ended<?""", (start, end)).fetchone()
    total.update(dict(ended))
    total.pop("provider")
    total.pop("project")
    return {"start": start, "end": end, "total": total, "groups": groups[:100], "partialGroups": len(groups) > 100}
