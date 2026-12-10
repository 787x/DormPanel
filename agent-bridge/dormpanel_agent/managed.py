"""Durable managed jobs and authorization. Provider calls stay outside SQLite transactions."""
import asyncio
from dataclasses import dataclass
import hashlib
import json
import logging
from pathlib import Path
import sqlite3
import threading
from uuid import UUID, uuid4

from .protocol import VERSION, clock, encode, identifier, stable

LOG = logging.getLogger("dormpanel.agent.managed")
SCOPES = frozenset(("task_control", "approval", "session_content", "git_write"))
PENDING = ("queued", "dependency", "resource")
ACTIVE = ("starting", "running", "waiting", "interrupting")
TERMINAL = ("succeeded", "failed", "cancelled", "unknown")
MAX_TASKS = 512
MAX_RECEIPTS = 8192
MAX_TEXT = 12_000
REQUEST_TTL = 180_000
CONTENT_TTL = 7 * 86_400_000

SCHEMA = (
    """CREATE TABLE IF NOT EXISTS managed_grants (
       client TEXT REFERENCES clients(id) ON DELETE CASCADE, project TEXT, scope TEXT,
       PRIMARY KEY(client,project,scope))""",
    """CREATE TABLE IF NOT EXISTS managed_workspaces (
       id TEXT PRIMARY KEY, project TEXT NOT NULL, base TEXT NOT NULL, state TEXT NOT NULL)""",
    """CREATE TABLE IF NOT EXISTS managed_sessions (
       id TEXT PRIMARY KEY, owner TEXT NOT NULL, provider TEXT NOT NULL, workspace TEXT NOT NULL,
       native TEXT, UNIQUE(provider,native))""",
    """CREATE TABLE IF NOT EXISTS managed_jobs (
       id TEXT PRIMARY KEY, session TEXT NOT NULL REFERENCES managed_sessions(id), owner TEXT NOT NULL,
       project TEXT NOT NULL, workspace TEXT NOT NULL, provider TEXT NOT NULL, priority INTEGER NOT NULL,
       title TEXT, prompt TEXT, result TEXT, deps TEXT NOT NULL, model TEXT, effort TEXT,
       created INTEGER NOT NULL, state TEXT NOT NULL, verified INTEGER NOT NULL DEFAULT 0,
       started INTEGER, ended INTEGER, attempt TEXT, generation TEXT, turn TEXT, observation TEXT,
       reason TEXT, tokens INTEGER, released INTEGER NOT NULL DEFAULT 0)""",
    """CREATE TABLE IF NOT EXISTS managed_receipts (
       owner TEXT, id TEXT, binding TEXT NOT NULL, action TEXT NOT NULL, target TEXT,
       project TEXT NOT NULL, state TEXT NOT NULL, time INTEGER NOT NULL, updated INTEGER NOT NULL,
       reason TEXT, PRIMARY KEY(owner,id))""",
    """CREATE TABLE IF NOT EXISTS managed_requests (
       id TEXT PRIMARY KEY, task TEXT NOT NULL REFERENCES managed_jobs(id),
       generation TEXT NOT NULL, native TEXT NOT NULL, category TEXT NOT NULL, context TEXT,
       binding TEXT NOT NULL, expires INTEGER NOT NULL, state TEXT NOT NULL, decision TEXT)""",
    """CREATE TABLE IF NOT EXISTS managed_shares (
       task TEXT REFERENCES managed_jobs(id), client TEXT REFERENCES clients(id) ON DELETE CASCADE,
       PRIMARY KEY(task,client))""",
    """CREATE TABLE IF NOT EXISTS managed_git_observations (
       job TEXT REFERENCES managed_jobs(id), boundary TEXT, body TEXT NOT NULL, PRIMARY KEY(job,boundary))""",
    "CREATE TABLE IF NOT EXISTS managed_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    """CREATE TABLE IF NOT EXISTS managed_audit (
       seq INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT, action TEXT, project TEXT, target TEXT,
       operation TEXT, binding TEXT, outcome TEXT, time INTEGER NOT NULL)""",
)


class ControlError(Exception):
    def __init__(self, status, reason):
        super().__init__(reason)
        self.status = status
        self.reason = reason


def ensure_schema(store):
    with store.tx() as db:
        for statement in SCHEMA:
            db.execute(statement)


def set_grants(store, client, project, scopes):
    ensure_schema(store)
    identifier(project)
    scopes = set(scopes)
    if not scopes <= SCOPES:
        raise ValueError("unknown control scope")
    with store.tx() as db:
        if not db.execute("SELECT 1 FROM clients WHERE id=?", (client,)).fetchone():
            raise ValueError("unknown device")
        db.execute("DELETE FROM managed_grants WHERE client=? AND project=?", (client, project))
        db.executemany("INSERT INTO managed_grants VALUES (?,?,?)", [(client, project, s) for s in scopes])
        if "task_control" not in scopes:
            db.execute("""UPDATE managed_jobs SET state='cancelled',ended=?,reason='permission_revoked'
                          WHERE owner=? AND project=? AND state IN ('queued','dependency','resource')""",
                       (clock(), client, project))
        audit(db, "local-admin", "grants", project, client, None, None, ",".join(sorted(scopes)))
        store.publish(db, {"type": "host.status", "controlChanged": True, "managedQueued": queue_count(db, client)}, client)


def manage_scheduler(store, action, task=None):
    ensure_schema(store)
    with store.tx() as db:
        if action == "pause":
            db.execute("INSERT OR IGNORE INTO managed_settings VALUES ('paused','1')")
        elif action == "resume":
            db.execute("DELETE FROM managed_settings WHERE key='paused'")
        elif action == "release":
            row = db.execute("SELECT project FROM managed_jobs WHERE id=? AND state='unknown' AND released=0",
                             (identifier(task),)).fetchone()
            if row is None:
                raise ValueError("task is not quarantined")
            db.execute("UPDATE managed_jobs SET released=1 WHERE id=?", (task,))
            audit(db, "local-admin", "release", row["project"], task, None, None, "operator_verified_stopped")
        store.publish(db, {"type": "host.status", "controlChanged": True})


def share_task(store, task, client, share):
    ensure_schema(store)
    with store.tx() as db:
        row = db.execute("SELECT project FROM managed_jobs WHERE id=?", (identifier(task),)).fetchone()
        if row is None or share and not scoped(db, client, row["project"], "task_control"):
            raise ValueError("task and device project grant required")
        if share:
            db.execute("INSERT OR IGNORE INTO managed_shares VALUES (?,?)", (task, client))
        else:
            db.execute("DELETE FROM managed_shares WHERE task=? AND client=?", (task, client))
        audit(db, "local-admin", "share" if share else "unshare", row["project"], task, None, None, client)
        store.publish(db, {"type": "host.status", "controlChanged": True, "managedQueued": queue_count(db, client)}, client)


def audit(db, actor, action, project, target, operation, binding, outcome):
    db.execute("""INSERT INTO managed_audit(actor,action,project,target,operation,binding,outcome,time)
                  VALUES (?,?,?,?,?,?,?,?)""", (actor, action, project, target, operation, binding, outcome, clock()))
    db.execute("DELETE FROM managed_audit WHERE seq <= last_insert_rowid()-16384")


def fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":"),
                                     ensure_ascii=True, allow_nan=False).encode("ascii")).hexdigest()


def checked_text(value, limit=MAX_TEXT):
    if not isinstance(value, str) or not value.strip() or len(value.encode("utf-8")) > limit or "\0" in value:
        raise ValueError("invalid control text")
    return value


def scoped(db, client, project, scope):
    return db.execute("""SELECT 1 FROM managed_grants g JOIN clients c ON c.id=g.client
                         WHERE g.client=? AND g.project=? AND g.scope=?""", (client, project, scope)).fetchone()


def queue_count(db, client):
    return db.execute("""SELECT COUNT(*) FROM managed_jobs j WHERE state IN ('queued','resource','dependency')
        AND (owner=? OR EXISTS (SELECT 1 FROM managed_shares s WHERE s.task=j.id AND s.client=?))
        AND EXISTS (SELECT 1 FROM managed_grants g WHERE g.project=j.project AND g.client=? AND g.scope='task_control')""",
        (client, client, client)).fetchone()[0]


def require(db, client, project, scope):
    if scoped(db, client, project, scope) is None:
        raise ControlError(403, "control permission required")


def response(row):
    return {"operationId": row["id"], "action": row["action"], "target": row["target"],
            "state": row["state"], "reason": row["reason"], "updated": row["updated"]}


def dependency_policy(row):
    raw = json.loads(row["deps"])
    return ("success", raw) if isinstance(raw, list) else (raw["mode"], raw["tasks"])


@dataclass(frozen=True)
class Project:
    root: Path
    providers: tuple
    use_existing: bool
    worktrees: Path | None
    base: str
    diff_paths: tuple


@dataclass
class PendingRequest:
    job: dict
    category: str
    context: dict
    future: asyncio.Future


class Managed:
    def __init__(self, store, config, providers):
        self.store = store
        self.providers = providers
        self.projects = {}
        values = config["projects"]
        if not isinstance(values, dict) or not 1 <= len(values) <= 16:
            raise ValueError("invalid managed project budget")
        for key, value in values.items():
            root = self.canonical(value["root"])
            worktrees = self.canonical(value["worktrees"]) if "worktrees" in value else None
            if worktrees and (worktrees == root or root in worktrees.parents or worktrees in root.parents):
                raise ValueError("worktree root must be separate from source repository")
            allowed = tuple(value["providers"])
            if not allowed or set(allowed) - {"codex", "claude"}:
                raise ValueError("invalid managed project providers")
            diff_paths = value.get("diffPaths", [])
            if not isinstance(diff_paths, list) or len(diff_paths) > 16:
                raise ValueError("invalid project diff path budget")
            for path in diff_paths:
                checked_text(path, 240)
                if (":" in path or "\\" in path or any(part.casefold() in ("", ".", "..", ".git") for part in path.split("/"))
                        or any(ord(character) < 32 for character in path)):
                    raise ValueError("diff paths must be explicit project-relative paths")
            if value.get("allowDiff") is True and not diff_paths:
                raise ValueError("configure the paths authorized for diff reads")
            self.projects[identifier(key)] = Project(root, allowed, value.get("useExisting") is True, worktrees,
                checked_text(value.get("base", "main"), 128), tuple(diff_paths) if value.get("allowDiff") is True else ())
        paths = [p.root for p in self.projects.values()] + [p.worktrees for p in self.projects.values() if p.worktrees]
        if any(a == b or a in b.parents or b in a.parents for i, a in enumerate(paths) for b in paths[i+1:]):
            raise ValueError("overlapping managed project roots")
        self.total = self.limit(config.get("parallel", 1), 4)
        self.limits = {p: self.limit(config.get("providerParallel", {}).get(p, 1), 4) for p in providers}
        self.signal = asyncio.Event()
        self.running = {}
        self.requests = {}
        self.wake = lambda: None
        self.rates = {}
        self.git_gate = threading.Lock()
        ensure_schema(store)
        with store.tx() as db:
            for key, project in self.projects.items():
                policy = fingerprint([str(project.root), str(project.worktrees) if project.worktrees else None])
                setting = "project-binding:" + key
                old = db.execute("SELECT value FROM managed_settings WHERE key=?", (setting,)).fetchone()
                reserved = db.execute("""SELECT 1 FROM managed_grants WHERE project=?
                    UNION ALL SELECT 1 FROM managed_jobs WHERE project=?
                    UNION ALL SELECT 1 FROM managed_workspaces WHERE project=? LIMIT 1""", (key, key, key)).fetchone()
                if old and old[0] != policy and reserved:
                    raise ValueError("managed project root changed; configure a new project identity")
                db.execute("INSERT OR REPLACE INTO managed_settings VALUES (?,?)", (setting, policy))

    @staticmethod
    def canonical(value):
        path = Path(value)
        if not path.is_absolute() or path.resolve(strict=True) != path or not path.is_dir():
            raise ValueError("managed roots must be canonical directories")
        return path

    @staticmethod
    def limit(value, maximum):
        if type(value) is not int or not 1 <= value <= maximum:
            raise ValueError("invalid managed limit")
        return value

    def change(self, db, owner, task=None):
        self.store.publish(db, {"type": "host.status", "controlChanged": True, "managedQueued": queue_count(db, owner)}, owner)
        if task:
            for row in db.execute("SELECT client FROM managed_shares WHERE task=? AND client!=?", (task, owner)):
                self.store.publish(db, {"type": "host.status", "controlChanged": True,
                                       "managedQueued": queue_count(db, row[0])}, row[0])

    def changed(self):
        self.signal.set()
        self.wake()

    def count_at(self, client, epoch, cursor):
        with self.store.tx(False) as db:
            if self.store.head(db) == cursor and self.store.meta(db, "epoch") == epoch:
                return queue_count(db, client)
            return None

    def workspace(self, db, value):
        identifier(value)
        project = self.projects.get(value)
        if project and project.use_existing:
            return value, project.root
        row = db.execute("SELECT * FROM managed_workspaces WHERE id=? AND state='ready'", (value,)).fetchone()
        if row and (project := self.projects.get(row["project"])) and project.worktrees:
            return row["project"], project.worktrees / value
        raise ControlError(404, "workspace unavailable")

    def recover(self):
        with self.store.tx() as db:
            now = clock()
            for row in db.execute("""SELECT observation FROM managed_jobs WHERE observation IS NOT NULL
                    AND state IN ('starting','running','waiting','interrupting')""").fetchall():
                self.store.remove_active(db, row["observation"])
            db.execute("""UPDATE managed_jobs SET state='unknown',reason='provider_recovery_required',ended=?
                          WHERE state IN ('starting','running','waiting','interrupting')""", (now,))
            db.execute("UPDATE managed_receipts SET state='unknown',reason='recovery_required',updated=? "
                       "WHERE state='dispatching' OR (state='accepted' AND action='interrupt')", (now,))
            db.execute("UPDATE managed_requests SET state='expired',context=NULL WHERE state IN ('pending','dispatching')")
            db.execute("UPDATE managed_workspaces SET state='unknown' WHERE state IN ('creating','removing')")
            self.prune(db, now)

    @staticmethod
    def prune(db, now):
        db.execute("UPDATE managed_jobs SET title=NULL,prompt=NULL,result=NULL WHERE ended<? AND prompt IS NOT NULL",
                   (now - CONTENT_TTL,))
        db.execute("UPDATE managed_requests SET context=NULL WHERE expires<? AND context IS NOT NULL", (now,))

    def job(self, db, client, key, scope="task_control"):
        row = db.execute("""SELECT j.* FROM managed_jobs j WHERE id=? AND (owner=? OR EXISTS (
            SELECT 1 FROM managed_shares s WHERE s.task=j.id AND s.client=?))""", (identifier(key), client, client)).fetchone()
        if row is None:
            raise ControlError(404, "task unavailable")
        if row["project"] not in self.projects or row["provider"] not in self.projects[row["project"]].providers:
            raise ControlError(403, "task project or provider no longer authorized")
        require(db, client, row["project"], "task_control")
        require(db, client, row["project"], scope)
        return row

    @staticmethod
    def public_job(row):
        return {key: row[key] for key in ("id", "session", "project", "workspace", "provider", "priority",
            "created", "state", "verified", "started", "ended", "attempt", "observation", "reason", "tokens")} | {
            "dependencyMode": dependency_policy(row)[0], "dependencies": dependency_policy(row)[1]}

    def snapshot(self, client):
        with self.store.tx(False) as db:
            projects = []
            for project, settings in self.projects.items():
                scopes = sorted(s for s in SCOPES if scoped(db, client, project, s))
                if not scopes:
                    continue
                spaces = [project] if settings.use_existing else []
                spaces.extend(r[0] for r in db.execute(
                    "SELECT id FROM managed_workspaces WHERE project=? AND state='ready' ORDER BY id", (project,)))
                projects.append({"id": project, "scopes": scopes, "workspaces": spaces,
                    "providers": [p for p in settings.providers if p in self.providers],
                    "worktree": settings.worktrees is not None, "base": settings.base,
                    "diff": bool(settings.diff_paths)})
            rows = db.execute("""SELECT j.* FROM managed_jobs j WHERE (owner=? OR EXISTS (
                SELECT 1 FROM managed_shares s WHERE s.task=j.id AND s.client=?)) AND EXISTS (
                SELECT 1 FROM managed_grants g WHERE g.client=? AND g.project=j.project AND g.scope='task_control')
                ORDER BY (ended IS NULL) DESC, priority DESC, created DESC LIMIT 64""", (client, client, client))
            tasks = [self.public_job(row) | {"title": row["title"] if
                scoped(db, client, row["project"], "session_content") else None} for row in rows
                if row["project"] in self.projects and row["provider"] in self.projects[row["project"]].providers]
            return {"version": 1, "hostId": self.store.host, "projects": projects, "tasks": tasks,
                    "providers": {key: getattr(p, "capabilities", {}) for key, p in self.providers.items()},
                    "parallel": self.total, "providerParallel": self.limits, "paused": self.paused(db)}

    def task(self, client, task, observation=False):
        with self.store.tx(False) as db:
            if observation:
                found = db.execute("SELECT id FROM managed_jobs WHERE observation=?", (identifier(task),)).fetchone()
                if not found:
                    raise ControlError(404, "task unavailable")
                task = found[0]
            row = self.job(db, client, task)
            value = self.public_job(row)
            value["messages"] = []
            if scoped(db, client, row["project"], "session_content"):
                value["title"] = row["title"]
                value["messages"] = [{"role": role, "text": text} for role, text in (
                    ("user", row["prompt"]), ("assistant", row["result"])) if text is not None]
            value["historicalGit"] = {r["boundary"]: json.loads(r["body"]) for r in db.execute(
                "SELECT boundary,body FROM managed_git_observations WHERE job=?", (task,))}
            value["requests"] = [{"id": r["id"], "kind": r["category"], "context": json.loads(r["context"]),
                "fingerprint": r["binding"], "expires": r["expires"]} for r in db.execute(
                """SELECT * FROM managed_requests WHERE task=? AND generation=? AND state='pending'
                   AND expires>? AND context IS NOT NULL ORDER BY expires""", (task, row["generation"], clock()))
                if r["id"] in self.requests and scoped(db, client, row["project"],
                    "approval" if r["category"] == "permission" else "task_control")]
            return value

    def receipt(self, client, operation):
        with self.store.tx(False) as db:
            row = db.execute("SELECT * FROM managed_receipts WHERE owner=? AND id=?",
                             (client, identifier(operation))).fetchone()
            if row is None:
                raise ControlError(404, "receipt unavailable")
            require(db, client, row["project"], self.scope(row["action"]))
            return response(row)

    def receipts(self, client):
        with self.store.tx(False) as db:
            items = [response(row) for row in db.execute(
                "SELECT * FROM managed_receipts WHERE owner=? ORDER BY updated DESC LIMIT 128", (client,))
                if scoped(db, client, row["project"], self.scope(row["action"]))]
            return {"items": items[:64]}

    def audit_page(self, client):
        with self.store.tx(False) as db:
            return {"hostId": self.store.host, "items": [dict(row) for row in db.execute("""
                SELECT a.seq,a.actor,a.action,a.project,a.target,a.operation,a.binding,a.outcome,a.time,r.decision
                FROM managed_audit a LEFT JOIN managed_requests r ON r.id=a.target WHERE actor=? AND EXISTS
                (SELECT 1 FROM managed_grants g WHERE g.client=a.actor AND g.project=a.project AND
                    g.scope='task_control') ORDER BY seq DESC LIMIT 64""", (client,))]}

    @staticmethod
    def scope(action):
        if action == "decide":
            return "approval"
        if action in ("worktreeCreate", "worktreeRemove"):
            return "git_write"
        return "task_control"

    async def command(self, client, data):
        operation = action = binding = None
        try:
            operation = str(UUID(data["operationId"]))
            if operation != data["operationId"]:
                raise ValueError()
            action = data["action"]
            binding = fingerprint(data)
            result, dispatch = self.accept(client, operation, action, binding, data)
        except (ValueError, KeyError, TypeError, AttributeError, OverflowError):
            raise ControlError(400, "invalid command") from None
        except ControlError as exc:
            if exc.status in (403, 409) and isinstance(action, str) and len(action) < 32:
                self.audit_rejection(client, operation, action, binding, data, exc)
            raise
        self.changed()
        if dispatch:
            await asyncio.shield(dispatch)
            return self.receipt(client, operation)
        return result

    def audit_rejection(self, client, operation, action, binding, data, error):
        with self.store.tx() as db:
            target = data.get("task")
            project = data.get("project")
            if isinstance(target, str) and len(target) <= 128:
                owned = db.execute("SELECT project FROM managed_jobs WHERE id=? AND owner=?",
                                   (target, client)).fetchone()
                project = owned[0] if owned else None
            else:
                target = None
                if not isinstance(project, str) or project not in self.projects:
                    project = None
            audit(db, client, action, project, target, operation, binding, error.reason)

    def accept(self, client, operation, action, binding, data):
        fields = {
            "create": {"title", "prompt", "provider", "workspace", "session", "priority", "dependencies",
                       "dependencyMode", "startMode", "model", "effort"},
            "cancel": {"task"}, "verify": {"task"}, "priority": {"task", "priority"},
            "interrupt": {"task"}, "steer": {"task", "prompt"}, "retry": {"task"},
            "decide": {"task", "request", "fingerprint", "approve"},
            "answer": {"task", "request", "fingerprint", "answers"},
            "worktreeCreate": {"project", "base", "confirm"}, "worktreeRemove": {"workspace", "confirm"},
        }
        if action not in fields or data.keys() - (fields[action] | {"operationId", "action"}):
            raise ValueError()
        dispatch = None
        with self.store.tx() as db:
            prior = db.execute("SELECT * FROM managed_receipts WHERE owner=? AND id=?", (client, operation)).fetchone()
            if prior:
                require(db, client, prior["project"], self.scope(prior["action"]))
                if prior["binding"] != binding:
                    raise ControlError(409, "operation identity already bound")
                return response(prior), None
            self.rate(client)
            if db.execute("SELECT COUNT(*) FROM managed_receipts").fetchone()[0] >= MAX_RECEIPTS:
                raise ControlError(503, "command budget exhausted")
            now, reason, state = clock(), None, "observed"
            scope = self.scope(action)
            if action == "create":
                project, _ = self.workspace(db, data["workspace"])
                require(db, client, project, scope)
                target = self.create(db, client, project, data, now)
                state = "received"
            elif action in ("worktreeCreate", "worktreeRemove"):
                from .managed_git import prepare
                project, target, args = prepare(self, db, client, action, data)
                state, dispatch = "dispatching", ("git", args)
            else:
                row = self.job(db, client, data["task"], scope)
                project, target = row["project"], row["id"]
                if action == "verify" and row["state"] == "succeeded":
                    db.execute("UPDATE managed_jobs SET verified=1 WHERE id=?", (target,))
                elif action in ("cancel", "priority") and row["state"] in PENDING:
                    if action == "cancel":
                        db.execute("UPDATE managed_jobs SET state='cancelled',ended=? WHERE id=?", (now, target))
                    else:
                        db.execute("UPDATE managed_jobs SET priority=? WHERE id=?", (self.priority(data["priority"]), target))
                elif action == "retry" and row["owner"] == client and row["state"] in ("failed", "cancelled") and row["prompt"] is not None:
                    dep_mode, deps = dependency_policy(row)
                    target = self.create(db, client, project, {"workspace": row["workspace"], "provider": row["provider"],
                        "title": row["title"], "prompt": row["prompt"], "priority": row["priority"],
                        "dependencyMode": dep_mode, "dependencies": deps, "model": row["model"], "effort": row["effort"]}, now)
                    state = "received"
                elif action in ("interrupt", "steer") and row["state"] in ("running", "waiting") and target in self.running:
                    if self.running[target].handle is None:
                        raise ControlError(409, "provider execution already ended")
                    if not getattr(self.providers.get(row["provider"]), "capabilities", {}).get(action):
                        raise ControlError(409, "provider operation unavailable")
                    if db.execute("""SELECT 1 FROM managed_receipts WHERE target=? AND action IN ('interrupt','steer')
                                    AND state='dispatching'""", (target,)).fetchone():
                        raise ControlError(409, "control operation in progress")
                    prompt = checked_text(data["prompt"]) if action == "steer" else None
                    if action == "interrupt":
                        db.execute("UPDATE managed_jobs SET state='interrupting' WHERE id=?", (target,))
                    state, dispatch = "dispatching", (action, (target, row["generation"], prompt))
                elif action in ("decide", "answer") and row["state"] == "waiting":
                    request, value = self.prepare_reply(db, row, action, data)
                    target = request
                    state, dispatch = "dispatching", ("reply", (request, value))
                else:
                    raise ControlError(409, "task state does not allow operation")
            db.execute("INSERT INTO managed_receipts VALUES (?,?,?,?,?,?,?,?,?,?)",
                       (client, operation, binding, action, target, project, state, now, now, reason))
            audit(db, client, action, project, target, operation, binding, state)
            self.change(db, client, data.get("task"))
            if "task" in data and row["owner"] != client:
                self.change(db, row["owner"])
            result = response(db.execute("SELECT * FROM managed_receipts WHERE owner=? AND id=?",
                                         (client, operation)).fetchone())
        future = asyncio.create_task(self.dispatch(client, operation, project, scope, *dispatch)) if dispatch else None
        return result, future

    def rate(self, client):
        stamp, count = self.rates.get(client, (0, 0))
        now = clock()
        if len(self.rates) > 64:
            self.rates = {key: value for key, value in self.rates.items() if now - value[0] < 10_000}
        count = count + 1 if now - stamp < 10_000 else 1
        self.rates[client] = (stamp if count > 1 else now, count)
        if count > 24:
            raise ControlError(429, "control rate exceeded")

    @staticmethod
    def priority(value):
        if type(value) is not int or not -5 <= value <= 5:
            raise ValueError()
        return value

    def create(self, db, client, project, data, now):
        workspace, provider = data["workspace"], data["provider"]
        self.workspace(db, workspace)
        if provider not in self.projects[project].providers or provider not in self.providers:
            raise ControlError(403, "provider unavailable for project")
        if db.execute("SELECT COUNT(*) FROM managed_jobs").fetchone()[0] >= MAX_TASKS:
            raise ControlError(503, "task budget exhausted")
        deps = data.get("dependencies", [])
        mode = data.get("dependencyMode", "success")
        start_mode = data.get("startMode", "queue")
        if (not isinstance(deps, list) or len(deps) > 8 or len(set(deps)) != len(deps) or
                mode not in ("success", "verified") or start_mode not in ("queue", "immediate")):
            raise ValueError()
        for key in deps:
            dep = self.job(db, client, key)
            if dep["workspace"] != workspace:
                raise ControlError(409, "dependency workspace mismatch")
            if start_mode == "immediate" and (dep["state"] != "succeeded" or mode == "verified" and not dep["verified"]):
                raise ControlError(409, "immediate run dependencies unfinished")
        if start_mode == "immediate":
            if self.paused(db) or db.execute("""SELECT 1 FROM managed_jobs
                WHERE state IN ('queued','starting','running','waiting','interrupting') OR
                workspace=? AND (ended IS NULL OR state='unknown' AND released=0) LIMIT 1""", (workspace,)).fetchone():
                raise ControlError(409, "immediate run resources unavailable")
        # Only previously committed tasks can be predecessors. Edges never change.
        session = data.get("session")
        if session:
            current = db.execute("SELECT * FROM managed_sessions WHERE id=? AND owner=?",
                                 (identifier(session), client)).fetchone()
            if not current or current["workspace"] != workspace or current["provider"] != provider or not current["native"]:
                raise ControlError(409, "session cannot be continued")
        else:
            session = str(uuid4())
            db.execute("INSERT INTO managed_sessions VALUES (?,?,?,?,NULL)", (session, client, provider, workspace))
        model, effort = data.get("model"), data.get("effort")
        capabilities = getattr(self.providers[provider], "capabilities", {})
        models = {m["id"]: m["efforts"] for m in capabilities.get("models", [])}
        if model is not None and model not in models or effort is not None and effort not in models.get(model, []):
            raise ControlError(400, "unsupported model selection")
        job = str(uuid4())
        db.execute("""INSERT INTO managed_jobs(id,session,owner,project,workspace,provider,priority,title,prompt,
                   deps,model,effort,created,state) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'queued')""",
                   (job, session, client, project, workspace, provider, self.priority(data.get("priority", 0)),
                    checked_text(data["title"], 160), checked_text(data["prompt"]),
                    encode({"mode": mode, "tasks": deps}), model, effort, now))
        return job

    @staticmethod
    def paused(db):
        return db.execute("SELECT 1 FROM managed_settings WHERE key='paused'").fetchone() is not None

    def claim(self):
        with self.store.tx() as db:
            now = clock()
            self.prune(db, now)
            if self.paused(db):
                return None
            active = db.execute("""SELECT provider, workspace, state FROM managed_jobs
                 WHERE state IN ('starting','running','waiting','interrupting') OR state='unknown' AND released=0""").fetchall()
            executing = [r for r in active if r["state"] != "unknown"]
            rows = db.execute("""SELECT * FROM managed_jobs WHERE state IN ('queued','dependency','resource')
                     ORDER BY priority + CAST(MAX(0,?-created)/600000 AS INTEGER) DESC, created,id""", (now,)).fetchall()
            for row in rows:
                dep_mode, dep_ids = dependency_policy(row)
                deps = [db.execute("SELECT state,result,verified FROM managed_jobs WHERE id=?", (key,)).fetchone()
                        for key in dep_ids]
                state, reason = None, None
                if not scoped(db, row["owner"], row["project"], "task_control"):
                    state, reason = "cancelled", "permission_revoked"
                elif any(d["state"] != "succeeded" or dep_mode == "verified" and not d["verified"] for d in deps):
                    state, reason = "dependency", "predecessor_not_verified" if dep_mode == "verified" else "predecessor_not_successful"
                elif (row["provider"] not in self.providers or row["project"] not in self.projects or
                      row["provider"] not in self.projects[row["project"]].providers):
                    state, reason = "resource", "provider_unavailable"
                elif (len(executing) >= self.total or any(a["workspace"] == row["workspace"] for a in active) or
                        sum(r["provider"] == row["provider"] for r in executing) >= self.limits[row["provider"]]):
                    state, reason = "resource", "workspace_or_provider_busy"
                else:
                    try:
                        _, path = self.workspace(db, row["workspace"])
                        self.canonical(path)
                    except (ControlError, ValueError, OSError):
                        state, reason = "resource", "workspace_unavailable"
                if state:
                    if (row["state"], row["reason"]) != (state, reason):
                        db.execute("UPDATE managed_jobs SET state=?,reason=?,ended=? WHERE id=?",
                                   (state, reason, now if state == "cancelled" else None, row["id"]))
                        self.change(db, row["owner"], row["id"])
                    continue
                attempt, generation = str(uuid4()), str(uuid4())
                observation = stable(self.store.host, row["provider"], "managed", row["session"], attempt, attempt)
                db.execute("""UPDATE managed_jobs SET state='starting',started=?,attempt=?,generation=?,
                              observation=?,reason=NULL WHERE id=?""", (now, attempt, generation, observation, row["id"]))
                session = db.execute("SELECT native FROM managed_sessions WHERE id=?", (row["session"],)).fetchone()
                self.change(db, row["owner"], row["id"])
                summaries = [d["result"][:1500] for d in deps if d["result"]] if (
                    scoped(db, row["owner"], row["project"], "session_content")) else []
                return dict(row) | {"attempt": attempt, "generation": generation, "observation": observation,
                    "path": path, "native": session[0], "summaries": summaries}
        return None

    async def run(self):
        try:
            while True:
                self.signal.clear()
                try:
                    while (job := self.claim()) is not None:
                        execution = Execution(self, job)
                        self.running[job["id"]] = execution
                        execution.worker = asyncio.create_task(execution.run())
                        self.wake()
                except sqlite3.Error:
                    LOG.warning("managed scheduling paused due to storage availability")
                self.wake()
                try:
                    await asyncio.wait_for(self.signal.wait(), 10)
                except TimeoutError:
                    pass
        finally:
            workers = [execution.worker for execution in self.running.values()]
            for worker in workers:
                worker.cancel()
            await asyncio.gather(*workers, return_exceptions=True)

    def prepare_reply(self, db, row, action, data):
        request = identifier(data["request"])
        record = db.execute("""SELECT * FROM managed_requests WHERE id=? AND task=? AND generation=?
                             AND state='pending' AND expires>?""",
                            (request, row["id"], row["generation"], clock())).fetchone()
        live = self.requests.get(request)
        if not record or not live or live.future.done() or record["binding"] != data["fingerprint"]:
            raise ControlError(409, "request unavailable or changed")
        if action == "decide" and live.category == "permission" and type(data["approve"]) is bool:
            value = data["approve"]
            if value and not live.context.get("canApprove"):
                raise ControlError(409, "provider request cannot be approved remotely")
        elif action == "answer" and live.category == "input":
            value = self.answers(live.context["questions"], data["answers"])
        else:
            raise ControlError(409, "request category mismatch")
        db.execute("UPDATE managed_requests SET state='dispatching',decision=? WHERE id=?",
                   (("approve" if value else "deny") if action == "decide" else "answer", request))
        return request, value

    @staticmethod
    def answers(questions, value):
        if value is None:
            return None
        if not isinstance(value, dict) or set(value) != {q["id"] for q in questions}:
            raise ValueError()
        for question in questions:
            answers = value[question["id"]]
            if not isinstance(answers, list) or not 1 <= len(answers) <= (8 if question.get("multiple") else 1):
                raise ValueError()
            for answer in answers:
                checked_text(answer, 1024)
                if not question.get("custom") and question.get("options") and answer not in question["options"]:
                    raise ValueError()
        return value

    async def dispatch(self, client, operation, project, scope, action, args):
        state, reason = "unknown", "external_result_unverified"
        try:
            with self.store.tx(False) as db:
                require(db, client, project, scope)
            if action == "reply":
                request, value = args
                live = self.requests.get(request)
                with self.store.tx(False) as db:
                    expires = db.execute("SELECT expires FROM managed_requests WHERE id=?", (request,)).fetchone()[0]
                    if live:
                        self.job(db, client, live.job["id"], scope)
                if not live or live.future.done() or expires <= clock():
                    raise ControlError(409, "request_expired")
                live.future.set_result((value, (client, operation, project, scope)))
                return
            if action == "git":
                from .managed_git import execute
                state, reason = await asyncio.to_thread(execute, self, client, project, *args)
            else:
                target, generation, text = args
                with self.store.tx(False) as db:
                    self.job(db, client, target, scope)
                execution = self.running.get(target)
                if not execution or execution.job["generation"] != generation or execution.handle is None:
                    raise ControlError(409, "execution_ended")
                if action == "interrupt":
                    await execution.handle.interrupt()
                else:
                    await execution.handle.steer(text)
                state, reason = "accepted", None
        except ControlError as exc:
            state, reason = "failed", exc.reason
            if action == "reply":
                with self.store.tx() as db:
                    db.execute("""UPDATE managed_requests SET state='pending',decision=NULL
                        WHERE id=? AND state='dispatching' AND expires>?""", (args[0], clock()))
        except asyncio.CancelledError:
            raise
        except Exception:
            LOG.warning("managed control dispatch result unavailable")
        finally:
            if action != "reply" or state == "failed":
                self.finish_receipt(client, operation, state, reason)

    def finish_receipt(self, client, operation, state, reason=None, db=None):
        if db is None:
            with self.store.tx() as tx:
                self.finish_receipt(client, operation, state, reason, tx)
            self.changed()
            return
        row = db.execute("SELECT * FROM managed_receipts WHERE owner=? AND id=?", (client, operation)).fetchone()
        if not row or row["state"] not in ("dispatching", "accepted"):
            return
        db.execute("UPDATE managed_receipts SET state=?,reason=?,updated=? WHERE owner=? AND id=?",
                   (state, reason, clock(), client, operation))
        audit(db, client, row["action"], row["project"], row["target"], operation, row["binding"], reason or state)
        self.change(db, client)


class Execution:
    def __init__(self, managed, job):
        self.managed = managed
        self.store = managed.store
        self.job = job
        self.handle = None
        self.worker = None
        self.order = 0

    def native(self, session, turn=None):
        with self.store.tx() as db:
            updates = db.execute("""UPDATE managed_sessions SET native=? WHERE id=? AND (native IS NULL OR native=?)""",
                                  (identifier(session), self.job["session"], session)).rowcount
            if not updates:
                raise ValueError("native session changed")
            if turn:
                db.execute("UPDATE managed_jobs SET turn=? WHERE id=?", (identifier(turn), self.job["id"]))

    def authorize(self):
        with self.store.tx(False) as db:
            require(db, self.job["owner"], self.job["project"], "task_control")
            project, path = self.managed.workspace(db, self.job["workspace"])
        if project != self.job["project"] or path != self.job["path"]:
            raise ControlError(409, "workspace_binding_changed")
        self.managed.canonical(self.job["path"])
        if self.job["workspace"] != project:
            from .git_projects import linked_metadata
            linked, common = linked_metadata(path)
            if linked == common or common != self.managed.projects[project].root / ".git":
                raise ControlError(409, "worktree_binding_changed")

    def emit(self, db, kind, data=None):
        self.order += 1
        job = self.job
        self.store.ingest(db, {"version": VERSION, "id": stable(job["attempt"], self.order),
            "type": kind, "sessionId": job["session"], "turnId": job["attempt"], "time": clock(),
            "order": self.order, "data": data or {}}, job["provider"], "managed", confidence="observed")

    def started(self, native, turn):
        self.native(native, turn)
        with self.store.tx() as db:
            db.execute("UPDATE managed_jobs SET state='running' WHERE id=? AND state='starting'", (self.job["id"],))
            if self.order == 0:
                self.emit(db, "task.started", {"projectId": self.job["project"]})
                self.emit(db, "task.updated", {"state": "WORKING"})
            self.managed.change(db, self.job["owner"], self.job["id"])
        self.managed.changed()

    def tool(self, native, tool, completed):
        if self.order == 0:
            return
        with self.store.tx() as db:
            self.emit(db, "tool.completed" if completed else "tool.started",
                      {"callId": stable(native), "tool": tool})
        self.managed.wake()

    async def observe_git(self, boundary):
        from .git_projects import GitProjects, GitUnavailable
        git = GitProjects({}, self.store.host)
        if git.git is None:
            return
        try:
            state = await asyncio.to_thread(git.scan, self.job["path"])
        except (GitUnavailable, OSError, ValueError, RuntimeError):
            return
        visible = {k: state[k] for k in ("head", "dirty", "changed", "untracked", "insertions", "deletions")
                   if k in state}
        with self.store.tx() as db:
            db.execute("INSERT OR REPLACE INTO managed_git_observations VALUES (?,?,?)",
                       (self.job["id"], boundary, encode(visible | {"observedAt": clock()})))

    async def ask(self, native, category, context, ttl=REQUEST_TTL):
        job = self.job
        if ttl < 1 or self.order == 0:
            return None, None
        if len(encode(context).encode("utf-8")) > 16_000:
            if category != "permission":
                return None, None
            context = {"type": context["type"], "canApprove": False, "reason": "request_context_exceeds_display_budget"}
        request = str(uuid4())
        future = asyncio.get_running_loop().create_future()
        with self.store.tx() as db:
            if db.execute("SELECT COUNT(*) FROM managed_requests WHERE task=?", (job["id"],)).fetchone()[0] >= 32:
                return None, None
            db.execute("INSERT INTO managed_requests VALUES (?,?,?,?,?,?,?,?,?,NULL)",
                (request, job["id"], job["generation"], str(native), category, encode(context),
                 fingerprint(context), clock() + ttl, "pending"))
            db.execute("UPDATE managed_jobs SET state='waiting' WHERE id=? AND state='running'", (job["id"],))
            self.emit(db, "approval.requested" if category == "permission" else "task.updated",
                      {"callId": request, "state": "WAITING_USER"})
            self.managed.change(db, job["owner"], job["id"])
        self.managed.requests[request] = PendingRequest(job, category, context, future)
        self.managed.changed()
        try:
            value, receipt = await asyncio.wait_for(future, ttl / 1000)
            with self.store.tx(False) as db:
                self.managed.job(db, receipt[0], job["id"], receipt[3])
                row = db.execute("SELECT expires FROM managed_requests WHERE id=?", (request,)).fetchone()
            if row["expires"] <= clock():
                self.managed.finish_receipt(receipt[0], receipt[1], "expired", "request_expired")
                return None, None
            return value, receipt
        except ControlError:
            self.managed.finish_receipt(receipt[0], receipt[1], "failed", "permission_revoked")
            return None, None
        except TimeoutError:
            return None, None
        finally:
            self.managed.requests.pop(request, None)
            with self.store.tx() as db:
                db.execute("""UPDATE managed_requests SET state=CASE WHEN state='dispatching' THEN 'resolved'
                           ELSE 'expired' END,context=NULL WHERE id=?""", (request,))
                if not any(r.job["id"] == job["id"] for r in self.managed.requests.values()):
                    db.execute("UPDATE managed_jobs SET state='running' WHERE id=? AND state='waiting'", (job["id"],))
                self.emit(db, "approval.resolved" if category == "permission" else "tool.completed", {"callId": request,
                          "requestKind": "PERMISSION" if category == "permission" else "INPUT"})
                self.managed.change(db, job["owner"], job["id"])
            self.managed.changed()

    async def run(self):
        job = self.job
        state, result, tokens, reason = "unknown", None, None, "provider_result_unverified"
        try:
            self.authorize()
            await self.observe_git("before")
            self.authorize()
            state, result, tokens = await self.managed.providers[job["provider"]].run(self)
            self.handle = None
            reason = None
            if state in ("succeeded", "failed", "cancelled"):
                await self.observe_git("after")
        except ControlError as exc:
            state, reason = "cancelled", exc.reason
        except asyncio.CancelledError:
            raise
        except Exception:
            LOG.warning("managed provider ended without a verified result")
        finally:
            self.managed.running.pop(job["id"], None)
            with self.store.tx() as db:
                db.execute("""UPDATE managed_jobs SET state=?,result=?,tokens=?,reason=?,ended=? WHERE id=?""",
                           (state, result, tokens, reason, clock(), job["id"]))
                if self.order and state != "unknown":
                    if tokens is not None:
                        self.emit(db, "usage.updated", {"tokens": tokens, "mode": "cumulative"})
                    self.emit(db, {"succeeded": "task.completed", "failed": "task.failed",
                                  "cancelled": "task.cancelled"}[state])
                if not self.order or state == "unknown":
                    if self.order:
                        self.store.remove_active(db, job["observation"])
                self.managed.change(db, job["owner"], job["id"])
                rows = db.execute("""SELECT owner,id,action FROM managed_receipts WHERE target=? AND state IN
                    ('dispatching','accepted') AND action IN ('interrupt','steer')""", (job["id"],)).fetchall()
                for row in rows:
                    if row["action"] == "interrupt" and state == "cancelled":
                        self.managed.finish_receipt(row["owner"], row["id"], "observed", db=db)
                    elif state == "unknown" or row["action"] == "interrupt":
                        self.managed.finish_receipt(row["owner"], row["id"], "unknown", reason, db=db)
            self.managed.changed()
