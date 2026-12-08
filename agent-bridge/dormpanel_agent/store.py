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
    MAX_ACTIVE, MAX_ALERTS, SESSION_EVENTS, TERMINAL, VERSION, WINDOW, clock, encode,
    normalize, reduce_task, stable,
)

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
"""


class BudgetError(Exception):
    pass


def digest(secret):
    return hashlib.sha256(secret.encode("utf-8")).hexdigest()


class Store:
    def __init__(self, path, disk_mib=128, window=WINDOW):
        self.path = path
        self.window = window
        self.disk_bytes = disk_mib * 1024 * 1024
        with self.connect() as db:
            schema = db.execute("PRAGMA user_version").fetchone()[0]
            if schema not in (0, 1) or (schema == 0 and db.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' LIMIT 1"
            ).fetchone()):
                raise ValueError("unsupported database schema")
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("BEGIN IMMEDIATE;\n" + SCHEMA + "\nPRAGMA user_version=1;\nCOMMIT;")
        with self.tx() as db:
            for key in ("host", "epoch", "boot"):
                db.execute("INSERT OR IGNORE INTO meta VALUES (?,?)", (key, str(uuid4())))
            self.host = self.meta(db, "host")

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, isolation_level=None, timeout=3)
        try:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("PRAGMA synchronous=FULL")
            db.execute("PRAGMA journal_size_limit=4194304")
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
            self.publish(db, {"type": "host.status"})

    def head(self, db):
        return db.execute("SELECT COALESCE(MAX(seq),0) FROM stream").fetchone()[0]

    def publish(self, db, patch, client=None):
        body = {"version": VERSION, "hostId": self.host, "epoch": self.meta(db, "epoch"), **patch}
        cursor = db.execute("INSERT INTO stream(body) VALUES (?)", (encode([client, body]),))
        db.execute("DELETE FROM stream WHERE seq<=?", (cursor.lastrowid - self.window,))
        return cursor.lastrowid

    def ingest(self, db, raw, provider, source, origin="live", confidence="reported"):
        event = normalize(raw, self.host, provider, source, origin, confidence)
        inserted = db.execute("INSERT OR IGNORE INTO seen VALUES (?)", (event["eventId"],))
        if not inserted.rowcount:
            return None
        kind = event["type"]
        if kind in SESSION_EVENTS:
            old = db.execute("SELECT body FROM sessions WHERE id=?", (event["sessionKey"],)).fetchone()
            if old and json.loads(old[0])["sourceOrder"] >= event["sourceOrder"]:
                return None
            session = {key: event[key] for key in ("sessionKey", "sessionId", "provider", "sourceOrder")}
            session.update(state=kind.split(".")[1], data=event["data"])
            db.execute("INSERT OR REPLACE INTO sessions VALUES (?,?,?)",
                       (event["sessionKey"], event["time"], encode(session)))
            return self.publish(db, {"type": kind, "event": event})
        task_id = event["taskId"]
        old = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
        if not old and db.execute("SELECT 1 FROM publishers_history WHERE task=?", (task_id,)).fetchone():
            return None
        if not old and kind != "task.started":
            if db.execute("SELECT COUNT(*) FROM pending").fetchone()[0] >= 1024:
                raise BudgetError("pending event budget")
            db.execute("INSERT INTO pending VALUES (?,?,?)", (event["eventId"], task_id, encode(event)))
            return None
        seq = self.apply_task(db, event, old)
        if not old and seq is not None:
            staged = db.execute("SELECT body FROM pending WHERE task=? ORDER BY json_extract(body,'$.sourceOrder')",
                                (task_id,)).fetchall()
            db.execute("DELETE FROM pending WHERE task=?", (task_id,))
            for row in staged:
                next_event = json.loads(row[0])
                current = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
                seq = self.apply_task(db, next_event, current) or seq
        return seq

    def apply_task(self, db, event, old):
        task_id, origin, kind = event["taskId"], event["origin"], event["type"]
        provider = event["provider"]
        previous = json.loads(old[0]) if old else None
        task = reduce_task(previous, event, self.meta(db, "boot"))
        if task is None:
            return None
        if previous is None and db.execute("SELECT COUNT(*) FROM tasks WHERE ended IS NULL").fetchone()[0] >= MAX_ACTIVE:
            raise BudgetError("active task budget")
        db.execute("""INSERT INTO tasks VALUES (?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                   project=excluded.project,state=excluded.state,ended=excluded.ended,body=excluded.body""",
                   (task_id, provider, task["projectId"], task["state"], task["startedAt"], task["endedAt"],
                    encode(task)))
        alert = None
        changed_attention = not previous or (task["state"], task["wait"]) != (previous["state"], previous["wait"])
        if origin == "live" and changed_attention and task["state"] in TERMINAL | {"WAITING_USER"}:
            if db.execute("SELECT COUNT(*) FROM alerts").fetchone()[0] >= MAX_ALERTS:
                db.execute("INSERT OR IGNORE INTO meta VALUES ('alertsOverflow','1')")
            else:
                alert = {"id": stable(event["eventId"], "alert"), "taskId": task_id,
                     "kind": task["wait"] or task["state"], "time": clock(), "acknowledged": False}
                db.execute("INSERT INTO alerts VALUES (?,?,?,?)", (alert["id"], task_id, alert["time"], encode(alert)))
        return self.publish(db, {"type": kind, "event": event, "task": self.visible_task(task, self.meta(db, "boot")),
                                 "alert": alert, "alertsOverflow": self.alert_overflow(db)})

    @staticmethod
    def alert_overflow(db):
        return db.execute("SELECT 1 FROM meta WHERE key='alertsOverflow'").fetchone() is not None

    @staticmethod
    def visible_task(task, boot):
        task = task.copy()
        task["fresh"] = task["fresh"] and task.pop("boot") == boot
        task.pop("boot", None)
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
            return {"version": VERSION, "hostId": self.host, "epoch": self.meta(db, "epoch"),
                    "cursor": self.head(db), "tasks": [
                        self.visible_task(json.loads(row[0]), self.meta(db, "boot"))
                        for row in db.execute("SELECT body FROM tasks WHERE ended IS NULL ORDER BY id")
                    ], "providers": [json.loads(row[0]) for row in db.execute("SELECT body FROM providers ORDER BY id")],
                    "alerts": self.alerts(db, client), "alertsOverflow": self.alert_overflow(db)}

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
        return [dict(json.loads(row[0]), acknowledged=bool(row[1])) for row in db.execute("""
            SELECT a.body, ack.time FROM alerts a LEFT JOIN acknowledgements ack
            ON a.id=ack.alert AND ack.client=? ORDER BY a.created,a.id""", (client,))]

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
        cutoff = clock() - days * 86_400_000
        with self.tx() as db:
            removable = db.execute("""SELECT id FROM alerts WHERE created<?
                AND NOT EXISTS (SELECT 1 FROM clients c WHERE c.ack=1 AND NOT EXISTS
                    (SELECT 1 FROM acknowledgements k WHERE k.alert=alerts.id AND k.client=c.id)) LIMIT 128""",
                                   (cutoff,)).fetchall()
            for row in removable:
                db.execute("DELETE FROM alerts WHERE id=?", (row[0],))
                self.publish(db, {"type": "alert.removed", "alertId": row[0]})
            rows = db.execute("""SELECT id,body FROM tasks WHERE ended<?
                AND NOT EXISTS (SELECT 1 FROM alerts WHERE task=tasks.id) LIMIT 256""", (cutoff,)).fetchall()
            db.executemany("INSERT OR IGNORE INTO publishers_history VALUES (?,?)",
                           [(r[0], json.loads(r[1])["sourceOrder"]) for r in rows])
            db.executemany("DELETE FROM tasks WHERE id=?", [(r[0],) for r in rows])
            db.execute("DELETE FROM sessions WHERE updated<? AND json_extract(body,'$.state')='ended'", (cutoff,))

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
            results = [self.visible_task(json.loads(r[0]), self.meta(db, "boot"))
                       for r in db.execute(sql + " ORDER BY started DESC,id DESC LIMIT ?", (*params, limit + 1))]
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
        COUNT(ended) ended, COUNT(CASE WHEN state='FAILED' THEN 1 END) failed,
        COUNT(CASE WHEN state='CANCELLED' THEN 1 END) cancelled,
        COUNT(CASE WHEN ended IS NULL THEN 1 END) active,
        COUNT(CASE WHEN ended IS NULL AND json_extract(body,'$.fresh')=1
            AND json_extract(body,'$.boot')=? AND json_extract(body,'$.updatedAt') BETWEEN ? AND ? THEN 1 END)
                observedActive,
        SUM(ended-started) executionMs, COUNT(ended) executionSamples,
        SUM(json_extract(body,'$.waitingMs')) waitingMs, COUNT(json_extract(body,'$.waitingMs')) waitingSamples,
        SUM(CAST(json_extract(body,'$.tokens') AS REAL)) tokens, COUNT(json_extract(body,'$.tokens')) tokenSamples,
        SUM(json_extract(body,'$.toolCalls')) toolCalls, COUNT(json_extract(body,'$.toolCalls')) toolSamples
        FROM tasks WHERE started>=? AND started<?"""
    now = clock()
    params = (Store.meta(db, "boot"), now - 120_000, now, start, end)
    total = dict(db.execute(sql, params).fetchone())
    groups = [dict(row) for row in db.execute(
        sql + " GROUP BY provider,project ORDER BY COUNT(*) DESC,provider,project LIMIT 101", params)]
    total.pop("provider")
    total.pop("project")
    return {"start": start, "end": end, "total": total, "groups": groups[:100], "partialGroups": len(groups) > 100}
