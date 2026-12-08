"""Passive providers. Raw log lines never enter SQLite or the wire protocol."""
import hashlib
import json
import os
from uuid import UUID
from collections import OrderedDict
from datetime import datetime, timedelta
from itertools import islice
from pathlib import Path
import sqlite3

from .protocol import clock, identifier, stable
from .store import BudgetError

CHUNK = 256 * 1024
MAX_RECORD = 512 * 1024
DISCOVERY = 512
HOT_PATHS = 128
COLD_CACHE_PATHS = 4096
MAX_LINES = 128


def obj(value):
    return value if isinstance(value, dict) else {}


def valid_id(value):
    try:
        return identifier(value)
    except ValueError:
        return None


def pseudonym(value):
    return stable(value) if isinstance(value, str) and value else None


def filename(value):
    if isinstance(value, str):
        return value.rstrip("/\\").replace("\\", "/").rsplit("/", 1)[-1][:96]
    return None


def event_time(row):
    value = row.get("timestamp") or row.get("created_at")
    if isinstance(value, str):
        try:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            if parsed.tzinfo is not None:
                return max(0, int(parsed.timestamp() * 1000))
        except (ValueError, OverflowError, OSError):
            pass
    if type(value) is int and 0 < value < 100_000_000_000_000:
        return value if value > 100_000_000_000 else value * 1000
    return None


class Adapter:
    pattern = "**/*.jsonl"
    capabilities = ("state",)

    def __init__(self, root, enabled=True):
        self.root, self.enabled = Path(root), enabled
        self.discovery = None
        self.pending = OrderedDict()
        self.hot = OrderedDict()
        self.cold_done = OrderedDict()
        self.covered = False
        self.recent_covered = set()
        self.hot_pages = {}
        self.new_paths = OrderedDict()
        self.priority_root = None
        self.priority_dirs = OrderedDict()
        self.started = None

    def close(self):
        for entry in self.hot_pages.values():
            entry.close()
        self.hot_pages.clear()
        if self.discovery is not None:
            self.discovery.close()
            self.discovery = None
        if self.priority_root is not None:
            self.priority_root.close()
            self.priority_root = None

    def walk(self, directory, depth=0):
        # Include directories and irrelevant entries in the traversal budget.
        try:
            with os.scandir(directory) as entries:
                for entry in entries:
                    path = Path(entry.path)
                    yield path if entry.is_file(follow_symlinks=False) and self.matches(path) else None
                    if depth < 7 and entry.is_dir(follow_symlinks=False):
                        yield from self.walk(path, depth + 1)
        except OSError:
            yield None

    def matches(self, path):
        if self.id == "antigravity":
            return (len(path.relative_to(self.root).parts) == 4
                    and path.parts[-3:] == (".system_generated", "logs", "transcript.jsonl"))
        if self.id == "codex":
            return path.name.startswith("rollout-") and path.suffix == ".jsonl"
        return path.suffix == ".jsonl" and "subagents" not in path.relative_to(self.root).parts

    def hot_page(self, directory, budget):
        iterator = self.hot_pages.get(directory)
        covered = directory in self.recent_covered or self.covered
        try:
            if iterator is None:
                iterator = self.hot_pages[directory] = os.scandir(directory)
            for _ in range(budget):
                entry = next(iterator, None)
                if entry is None:
                    self.recent_covered.add(directory)
                    self.hot_pages.pop(directory).close()
                    break
                try:
                    path = Path(entry.path)
                    if entry.is_file(follow_symlinks=False) and self.matches(path):
                        if entry.stat(follow_symlinks=False).st_mtime_ns // 1_000_000 >= self.started - 120_000:
                            yield path, covered
                except OSError:
                    continue
        except FileNotFoundError:
            self.recent_covered.add(directory)
        except OSError:
            old = self.hot_pages.pop(directory, None)
            if old is not None:
                old.close()

    def trim_discovery(self, directories):
        for path in set(self.hot_pages) - directories:
            self.hot_pages.pop(path).close()
        self.recent_covered.intersection_update(directories)

    def discover_recent(self):
        if self.id != "codex":
            return
        today = datetime.now()
        directories = [self.root / day.strftime("%Y/%m/%d") for day in (today, today - timedelta(days=1))]
        self.trim_discovery(set(directories))
        for directory in directories:
            yield from self.hot_page(directory, 128)

    def discover_active_dirs(self):
        if self.id == "codex":
            return
        if self.priority_root is None:
            self.priority_root = os.scandir(self.root)
        for _ in range(96):
            entry = next(self.priority_root, None)
            if entry is None:
                self.priority_root.close()
                self.priority_root = None
                break
            try:
                if not entry.is_dir(follow_symlinks=False):
                    continue
                if self.id == "antigravity":
                    transcript = Path(entry.path).joinpath(".system_generated", "logs", "transcript.jsonl")
                    if transcript.is_file() and transcript.stat().st_mtime_ns // 1_000_000 >= self.started - 120_000:
                        yield transcript, self.covered
                elif entry.stat(follow_symlinks=False).st_mtime_ns // 1_000_000 >= self.started - 120_000:
                    directory = Path(entry.path)
                    self.priority_dirs.setdefault(directory, 0)
                    self.priority_dirs.move_to_end(directory)
            except OSError:
                continue
        while len(self.priority_dirs) > 8:
            self.priority_dirs.popitem(last=False)
        self.trim_discovery(set(self.priority_dirs))
        for directory in self.priority_dirs:
            yield from self.hot_page(directory, 64)

    def queue(self, path, discovered_live, prefer_hot=False):
        if path in self.hot or path in self.new_paths:
            return
        try:
            stat = path.stat()
        except OSError:
            return
        current = (stat.st_ino, stat.st_mtime_ns, stat.st_size)
        if self.cold_done.get(path) == current:
            self.cold_done.move_to_end(path)
            return
        if prefer_hot or stat.st_mtime_ns // 1_000_000 >= self.started - 120_000:
            self.pending.pop(path, None)
            if len(self.hot) < HOT_PATHS:
                self.hot[path] = (None, discovered_live)
            else:
                if len(self.new_paths) >= HOT_PATHS:
                    victim, (_, oldest) = min(self.new_paths.items(), key=lambda item: item[1][1])
                    if oldest >= stat.st_mtime_ns:
                        return
                    self.new_paths.pop(victim)
                    if len(self.pending) < 256:
                        self.pending.setdefault(victim, False)
                self.new_paths[path] = (discovered_live, stat.st_mtime_ns)
        elif len(self.pending) < 256:
            self.pending.setdefault(path, discovered_live)

    def scan(self, store, notify):
        if not self.enabled:
            store.status(self.id, "DISABLED", [])
            return
        if not self.root.is_dir():
            self.covered = False
            self.close()
            store.status(self.id, "UNAVAILABLE", [])
            return
        if self.started is None:
            self.started = clock()
        first_covered = self.covered
        if self.discovery is None:
            self.discovery = self.walk(self.root)
        for path, covered in self.discover_recent():
            self.queue(path, covered, prefer_hot=True)
        for path, covered in self.discover_active_dirs():
            self.queue(path, covered, prefer_hot=True)
        for _ in range(min(DISCOVERY, 256 - len(self.pending)) if len(self.pending) > 192 else DISCOVERY):
            try:
                path = next(self.discovery)
            except StopIteration:
                self.covered = True
                self.discovery = None
                break
            if path is not None:
                self.queue(path, first_covered)
            if len(self.pending) >= 256:
                break

        # Dated Codex sessions and previously active files are checked ahead of backfill.
        active = []
        degraded = False
        for path, (fingerprint, discovered_live) in list(self.hot.items()):
            try:
                st = path.stat()
                current = (st.st_ino, st.st_mtime_ns, st.st_size)
            except OSError:
                self.hot.pop(path, None)
                continue
            if fingerprint != current:
                active.append((path, current, discovered_live))
        newest = sorted(active, key=lambda item: item[1][1], reverse=True)[:2]
        selected = newest + [item for item in active if item not in newest][:8 - len(newest)]
        arrivals = list(self.new_paths.items())
        oldest = arrivals[:1]
        latest = sorted(arrivals[1:], key=lambda item: item[1][1], reverse=True)[:3]
        for path, (discovered_live, _) in oldest + latest:
            self.new_paths.pop(path)
            selected.append((path, None, discovered_live))
        for path, discovered_live in list(self.pending.items())[:4]:
            self.pending.pop(path)
            if path not in self.hot and path not in self.new_paths:
                selected.append((path, None, discovered_live))
        for path, fingerprint, discovered_live in selected:
            try:
                bad, more, inspected = self.tail(path, store, notify, discovered_live)
                degraded |= bad
                if path in self.hot:
                    self.hot[path] = (None if more else fingerprint, discovered_live)
                    self.hot.move_to_end(path)
                elif more:
                    self.pending[path] = discovered_live
                elif fingerprint is None and len(self.hot) >= HOT_PATHS and inspected:
                    # Replace only a path whose latest observed generation has been read.
                    victim = next((key for key, (stamp, _) in self.hot.items() if stamp is not None), None)
                    if victim is not None:
                        stamp, _ = self.hot.pop(victim)
                        self.cold_done[victim] = stamp
                        self.hot[path] = (inspected, discovered_live)
                    else:
                        self.cold_done[path] = inspected
                    if len(self.cold_done) > COLD_CACHE_PATHS:
                        self.cold_done.popitem(last=False)
                else:
                    self.cold_done[path] = inspected
                    if len(self.cold_done) > COLD_CACHE_PATHS:
                        self.cold_done.popitem(last=False)
            except OSError:
                degraded = True
                self.pending.pop(path, None)
        partial = self.discovery is not None or bool(self.pending) or bool(self.new_paths) or degraded
        state = "PARTIAL" if partial else "OBSERVING" if self.hot or selected else "UNAVAILABLE"
        store.status(self.id, state, self.capabilities)

    def tail(self, path, store, notify, discovered_live=False):
        resolved = path.resolve()
        if not resolved.is_relative_to(self.root.resolve()) or path.is_symlink():
            return True, False, None
        key = stable(self.id, str(resolved))
        emitted = False
        with path.open("rb") as file, store.tx() as db:
            stat = os.fstat(file.fileno())
            inode = [stat.st_dev, stat.st_ino]
            file_id = stable(self.id, *inode)
            prior = db.execute("SELECT body,touched FROM sources WHERE id=?", (key,)).fetchone()
            moved = False
            if prior is None:
                prior = db.execute("SELECT body,touched FROM sources WHERE file_id=? ORDER BY touched DESC LIMIT 1",
                                   (file_id,)).fetchone()
                moved = prior is not None
            cursor = json.loads(prior[0]) if prior else {}
            boot = store.meta(db, "boot")
            offset, probe = cursor.get("offset", 0), cursor.get("probe", cursor.get("offset", 0))
            file.seek(max(0, probe - 128))
            signature = hashlib.sha256(file.read(min(probe, 128))).hexdigest()
            file.seek(0)
            head = hashlib.sha256(file.read(min(probe, 128))).hexdigest()
            unchanged = (cursor.get("head", head) == head and cursor.get("inode") == inode and probe <= stat.st_size
                         and cursor.get("signature") == signature)
            if not unchanged:
                known = db.execute("SELECT 1 FROM sources WHERE file_id=? LIMIT 1", (file_id,)).fetchone()
                admit_live = (not prior and not known and discovered_live and self.started is not None
                              and stat.st_mtime_ns // 1_000_000 >= self.started)
                prior_context = cursor.get("context", {})
                context = {}
                if prior and cursor.get("inode") == inode and cursor.get("head") == head and probe >= 128:
                    # The prefix identifies the session, not necessarily the turn at the cut.
                    context = {k: prior_context[k] for k in ("session", "toolOwners") if k in prior_context}
                context["replacement"] = bool(prior or known)
                cursor = {"generation": cursor.get("generation", 0) + 1,
                          "recovered": bool(prior or known), "inode": inode, "offset": 0, "probe": 0, "baseline": 0 if admit_live else stat.st_size,
                          "newLiveAfter": self.started if admit_live else None, "boot": boot,
                          "context": context, "skip": False}
                offset = probe = 0
            elif cursor.get("boot") != boot or moved:
                cursor.update(baseline=stat.st_size, newLiveAfter=None, boot=boot, recovered=True)
            context = cursor["context"]
            context["labels"] = getattr(self, "public_labels", False)
            if self.id == "antigravity":
                context["session"] = valid_id(path.relative_to(self.root).parts[0])
            elif self.id == "codex" and not context.get("session"):
                try:
                    session = str(UUID(path.stem[-36:]))
                except ValueError:
                    session = None
                if session and db.execute("SELECT 1 FROM sessions WHERE id=?",
                                          (stable(store.host, self.id, self.id, session),)).fetchone():
                    context["session"] = session
                    context["replacement"] = True
            file.seek(probe)
            chunk = file.read(CHUNK)
            index = 0
            processed = 0
            extra = 0
            degraded = cursor.get("bad", False)
            while index < len(chunk) and processed < MAX_LINES:
                newline = chunk.find(b"\n", index)
                if newline < 0:
                    index = len(chunk)
                    if probe + index - offset > MAX_RECORD:
                        cursor["skip"] = degraded = True
                        offset = probe + index
                    break
                end = probe + newline + 1
                processed += 1
                start = offset
                offset = end
                if cursor["skip"] or end - start > MAX_RECORD + 1:
                    cursor["skip"] = False
                    degraded = True
                    index = newline + 1
                    continue
                if start < probe:
                    # Re-read one spanning record. No raw bytes are stored in SQLite.
                    extra += probe - start
                    file.seek(start)
                    row = file.read(end - start - 1)
                else:
                    row = chunk[start - probe:newline]
                index = newline + 1
                try:
                    record = obj(json.loads(row))
                    if self.id == "codex":
                        payload = obj(record.get("payload"))
                        native_session = valid_id(payload.get("session_id") or record.get("session_id"))
                        if native_session and record.get("type") != "session_meta":
                            if context.get("session") and context["session"] != native_session:
                                degraded = True
                                continue
                            context.setdefault("session", native_session)
                            if not context.get("sawMeta"):
                                context["replacement"] = True
                        if start == 0:
                            context["originPrefix"] = record.get("type") == "session_meta" and not context.get("replacement")
                        if not context.get("turn") and record.get("type") != "session_meta" and (
                            not valid_id(payload.get("turn_id")) and not payload.get("call_id")
                            and payload.get("type") != "token_count"
                        ):
                            degraded = True
                    if self.id == "claude":
                        links = []
                        def lookup(ref):
                            return store.claude_turn(db, context.get("session"), ref)
                        events = self.project(record, context, lookup, links)
                    else:
                        events = self.project(record, context)
                except (ValueError, RecursionError, TypeError, KeyError, AttributeError):
                    degraded = True
                    continue
                for raw in events:
                    live_after = cursor.get("newLiveAfter")
                    origin = ("live" if start >= cursor["baseline"] else
                              "recovered" if cursor.get("recovered") else "backfill")
                    if origin == "live" and live_after is not None and raw["time"] < live_after:
                        origin = "backfill"
                    try:
                        emitted |= store.ingest(db, raw, self.id, self.id, origin, "observed",
                                                log_record=True, trusted_order=unchanged or
                                                origin == "live", display=context["labels"],
                                                continuation=self.id == "codex" and context.get("replacement") and
                                                bool(valid_id(obj(record.get("payload")).get("turn_id"))),
                                                unproven_order=self.id == "codex" and
                                                bool(context.get("replacement"))) is not None
                    except ValueError:
                        degraded = True
                if self.id == "claude" and links:
                    for ref, turn in links:
                        store.claude_link(db, context["session"], ref, turn)
                    emitted |= store.resolve_claude_hooks(db, context["session"], context["labels"]) is not None
                if extra:
                    # A pass reads at most CHUNK plus one spanning record.
                    break
            cursor["offset"] = offset
            cursor["probe"] = probe + index
            file.seek(max(0, cursor["probe"] - 128))
            cursor["signature"] = hashlib.sha256(file.read(min(cursor["probe"], 128))).hexdigest()
            file.seek(0)
            cursor["head"] = hashlib.sha256(file.read(min(cursor["probe"], 128))).hexdigest()
            cursor["bad"] = degraded or bool(offset and not context.get("order"))
            touched = clock() if not unchanged or moved or cursor["probe"] > probe else prior["touched"]
            db.execute("""INSERT INTO sources(id,body,touched,file_id) VALUES (?,?,?,?)
                          ON CONFLICT(id) DO UPDATE SET body=excluded.body,touched=excluded.touched,
                          file_id=excluded.file_id""", (key, json.dumps(cursor), touched, file_id))
        if emitted:
            notify()
        return cursor["bad"], cursor["probe"] < stat.st_size, (stat.st_ino, stat.st_mtime_ns, stat.st_size)

    @staticmethod
    def event(ctx, row, kind, data=None, identity=None, session_only=False, turn_id=None):
        when = event_time(row)
        turn = turn_id or ctx.get("turn")
        if when is None or not ctx.get("session") or (not session_only and not turn):
            return []
        ctx["order"] = ctx.get("order", 0) + 1
        if ctx.get("recordTime") != when:
            ctx["recordTime"], ctx["recordTie"] = when, 0
        ctx["recordTie"] = min(1023, ctx["recordTie"] + 1)
        base = {"version": 1, "type": kind, "time": when,
                "order": when * 1024 + ctx["recordTie"], "sessionId": ctx["session"],
                "id": stable(ctx["session"], identity or stable(row), kind), "data": data or {}}
        if not session_only:
            base["turnId"] = turn
        return [base]


def steps(items, labels=False):
    if not isinstance(items, list):
        return []
    output = []
    for index, value in enumerate(items[:16]):
        step = obj(value)
        title = step.get("step") or step.get("title") or step.get("content") or step.get("description")
        if not isinstance(title, str) or not title:
            continue
        status = step.get("status")
        if status == "done":
            status = "completed"
        allowed = ("pending", "in_progress", "completed", "failed", "skipped")
        item = {"id": stable(index, title), "status": status if status in allowed else "unknown"}
        if labels:
            item["title"] = title[:96]
        output.append(item)
    return output


class Codex(Adapter):
    id = "codex"
    pattern = "**/rollout-*.jsonl"
    capabilities = ("state", "tools", "plan", "tokens", "files", "waitInput")

    def project(self, row, ctx):
        category, payload = row.get("type"), obj(row.get("payload"))
        kind = payload.get("type")
        if category == "session_meta" and valid_id(payload.get("id")):
            ctx["sawMeta"] = True
            ctx.update(session=payload["id"], project=pseudonym(payload.get("cwd")),
                       projectLabel=filename(payload.get("cwd")) if ctx.get("labels") else None)
            version = valid_id(payload.get("cli_version"))
            return self.event(ctx, row, "session.started",
                              {"projectId": ctx["project"], "providerVersion": version}, session_only=True)
        if category == "turn_context":
            ctx["model"] = valid_id(payload.get("model"))
            if valid_id(payload.get("turn_id")) == ctx.get("turn"):
                return self.event(ctx, row, "task.updated", {"state": "THINKING", "modelId": ctx["model"]})
        if category == "event_msg":
            turn = valid_id(payload.get("turn_id"))
            if kind in ("task_started", "turn_started") and turn:
                ctx["turn"] = turn
                ctx["turnVersion"] = ctx.get("turnVersion", 0) + 1
                ctx["turnBase"] = ctx.get("boundaryTotal")
                if ctx["turnBase"] is not None and (predecessor := ctx.get("boundaryTurn")):
                    dependencies = ctx.setdefault("counterDependents", {})
                    dependencies[predecessor] = [turn, ctx["turnBase"]]
                    if len(dependencies) > 64:
                        del dependencies[next(iter(dependencies))]
                ctx["turnTotal"] = None
                ctx["turnCounterTime"] = None
                ctx["validCounter"] = True
                ctx["boundaryTotal"] = None
                ctx["boundaryTurn"] = None
                return self.event(ctx, row, "task.started",
                                  {"projectId": ctx.get("project"), "modelId": ctx.get("model"),
                                   "projectLabel": ctx.get("projectLabel"), "tokenCounterBase": ctx["turnBase"]}, turn)
            if kind in ("task_complete", "turn_complete") and turn:
                if turn == ctx.get("turn") and ctx.get("validCounter"):
                    ctx["boundaryTotal"] = ctx.get("turnTotal")
                    ctx["boundaryTurn"] = turn
                return self.event(ctx, row, "task.failed" if payload.get("error") else "task.completed",
                                  identity=turn, turn_id=turn)
            if kind in ("turn_aborted", "task_aborted") and turn:
                if turn == ctx.get("turn") and ctx.get("validCounter"):
                    ctx["boundaryTotal"] = ctx.get("turnTotal")
                    ctx["boundaryTurn"] = turn
                return self.event(ctx, row, "task.cancelled", identity=turn, turn_id=turn)
            if kind == "token_count":
                usage = obj(payload.get("info"))
                total = obj(usage.get("total_token_usage")).get("total_tokens")
                last = obj(usage.get("last_token_usage")).get("total_tokens")
                bound_turn = turn or ctx.get("turn")
                if type(total) is not int or total < 0:
                    return []
                if not bound_turn:
                    if total == 0 and ctx.get("sawMeta"):
                        ctx["boundaryTotal"] = 0
                    return []
                zero = (bound_turn == ctx.get("turn") and ctx.get("originPrefix") and ctx.get("turnVersion") == 1 and
                        ctx.get("turnTotal") is None and type(last) is int and total == last and last > 0)
                invalidation = []
                timestamp = event_time(row)
                if bound_turn == ctx.get("turn") and timestamp is not None and (
                    ctx.get("turnCounterTime") is None or timestamp >= ctx["turnCounterTime"]
                ):
                    previous = ctx.get("turnTotal")
                    if previous is not None and total < previous:
                        ctx["validCounter"] = False
                        ctx["boundaryTotal"] = None
                    ctx["turnCounterTime"] = timestamp
                    ctx["turnTotal"] = total
                    # An explicitly or contextually attributed counter can complete a
                    # boundary until another turn starts. Never inherit a broken counter.
                    if ctx.get("boundaryTurn") == bound_turn and ctx["validCounter"]:
                        ctx["boundaryTotal"] = total
                elif turn and (dependency := ctx.get("counterDependents", {}).get(turn)):
                    dependent, baseline = dependency
                    # Keep the old turn's observation, but retract a dependent estimate
                    # when the preceding turn's boundary is no longer established.
                    if total > baseline:
                        del ctx["counterDependents"][turn]
                        invalidation = self.event(ctx, row, "usage.updated",
                                                  {"mode": "cumulative", "tokens": 0, "sessionCounter": True,
                                                   "baselineInvalidated": True},
                                                  identity=stable(row, "ambiguous-boundary"), turn_id=dependent)
                return self.event(ctx, row, "usage.updated", {"mode": "cumulative", "tokens": total,
                                  "sessionCounter": True, "zeroEvidence": bool(zero)}, turn_id=bound_turn) + invalidation
            if not ctx.get("turn") or (turn and turn != ctx["turn"]):
                return []
            if kind == "user_message":
                return self.event(ctx, row, "task.updated", {"state": "THINKING"})
        if category != "response_item":
            return []
        if kind in ("function_call", "custom_tool_call", "function_call_output", "custom_tool_call_output"):
            call = valid_id(payload.get("call_id"))
            if not call:
                return []
            owners = ctx.setdefault("toolOwners", {})
            explicit = valid_id(payload.get("turn_id"))
            if kind.endswith("_output"):
                owner = explicit or owners.get(call)
                return self.event(ctx, row, "tool.completed", {"callId": call}, call, turn_id=owner) if owner else []
            owner = explicit or ctx.get("turn")
            if not owner:
                return []
            owners[call] = owner
            if len(owners) > 128:
                del owners[next(iter(owners))]
            name = payload.get("name")
            result = self.event(ctx, row, "tool.started", {"callId": call, "tool": name}, call, turn_id=owner)
            if name == "update_plan":
                args = obj(json.loads(payload.get("arguments", "{}")))
                result += self.event(ctx, row, "plan.updated", {"steps": steps(args.get("plan"), ctx.get("labels"))}, call, turn_id=owner)
            if name == "request_user_input":
                result += self.event(ctx, row, "task.updated", {"state": "WAITING_USER", "callId": call}, call, turn_id=owner)
            if name == "apply_patch" and isinstance(payload.get("input"), str):
                for part in payload["input"].splitlines()[:200]:
                    if part.startswith(("*** Update File: ", "*** Add File: ", "*** Delete File: ")):
                        file_id = pseudonym(part.split(": ", 1)[1])
                        if file_id and result:
                            result[0]["data"].update(fileId=file_id, fileAccess="INTENDED_WRITE")
                            if ctx.get("labels"):
                                result[0]["data"]["fileLabel"] = filename(part.split(": ", 1)[1])
                            break
            return result
        return []


class Claude(Adapter):
    id = "claude"
    capabilities = ("state", "tools", "tokens", "files", "permissionObservation", "waitInput")

    def project(self, row, ctx, lookup=None, links=None):
        lookup = lookup or (lambda _: None)
        links = [] if links is None else links
        session, uid = valid_id(row.get("sessionId")), valid_id(row.get("uuid"))
        if session is None or uid is None or row.get("isSidechain") is True:
            return []
        if ctx.get("session") not in (None, session):
            return []
        ctx["session"] = session
        message = obj(row.get("message"))
        content = message.get("content")
        blocks = content[:64] if isinstance(content, list) else []
        results = [obj(block) for block in blocks if obj(block).get("type") == "tool_result"]
        if row.get("type") == "user" and not results and row.get("isMeta") is not True and (
            isinstance(content, str) or any(obj(b).get("type") == "text" for b in blocks)
        ):
            ctx["turn"] = uid
            links.append(("row:" + uid, uid))
            prompt = valid_id(row.get("promptId") or row.get("prompt_id"))
            if prompt:
                links.append(("prompt:" + prompt, uid))
            return self.event(ctx, row, "task.started", {"projectId": pseudonym(row.get("cwd")),
                              "projectLabel": filename(row.get("cwd")) if ctx.get("labels") else None}, uid)
        output = []
        parent = valid_id(row.get("parentUuid"))
        parent_turn = lookup("row:" + parent) if parent else ctx.get("turn")
        if parent_turn:
            links.append(("row:" + uid, parent_turn))
        for block in [obj(b) for b in blocks]:
            kind = block.get("type")
            call = valid_id(block.get("tool_use_id" if kind == "tool_result" else "id"))
            if not call:
                continue
            if kind == "tool_use" and parent_turn:
                links.append(("call:" + call, parent_turn))
                name = block.get("name")
                data = {"callId": call, "tool": name}
                path = obj(block.get("input")).get("file_path")
                if (file_id := pseudonym(path)) and name in ("Read", "Write", "Edit"):
                    data.update(fileId=file_id, fileAccess="READ" if name == "Read" else "INTENDED_WRITE")
                    if ctx.get("labels"):
                        data["fileLabel"] = filename(path)
                output += self.event(ctx, row, "tool.started", data, call, turn_id=parent_turn)
            if kind == "tool_result":
                owner = lookup("call:" + call)
                if owner:
                    links.append(("row:" + uid, owner))
                    output += self.event(ctx, row, "tool.completed",
                                         {"callId": call, "error": block.get("is_error") is True},
                                         call, turn_id=owner)
        usage = obj(message.get("usage"))
        numbers = [usage.get("input_tokens"), usage.get("output_tokens")]
        if parent_turn and message.get("stop_reason") and valid_id(message.get("id")) and all(
            type(n) is int for n in numbers
        ):
            output += self.event(ctx, row, "usage.updated", {"mode": "delta", "tokens": sum(numbers)},
                                 message["id"], turn_id=parent_turn)
        if parent_turn and message.get("stop_reason") == "end_turn":
            output += self.event(ctx, row, "task.completed", identity=parent_turn, turn_id=parent_turn)
        return output


class Antigravity(Adapter):
    id = "antigravity"
    pattern = "*/.system_generated/logs/transcript.jsonl"
    capabilities = ("state", "tools", "plan", "waitInput")

    def project(self, row, ctx):
        kind = row.get("type")
        upstream = valid_id(row.get("id")) or stable(row)
        native_turn = valid_id(row.get("turn_id") or row.get("turnId"))
        if kind == "USER_INPUT" and row.get("source") == "USER_EXPLICIT":
            ctx["turn"] = native_turn or upstream
            return self.event(ctx, row, "task.started", identity=upstream)
        if kind in ("task_complete", "completed", "task_failed", "task_cancelled") or (
            kind == "error" and row.get("scope") == "turn"
        ):
            outcome = ("task.failed" if kind in ("task_failed", "error") else
                       "task.cancelled" if kind == "task_cancelled" else "task.completed")
            return self.event(ctx, row, outcome, identity=upstream, turn_id=native_turn)
        calls = row.get("tool_calls")
        output = []
        for index, call in enumerate(calls[:16] if isinstance(calls, list) else []):
            call = obj(call)
            name = call.get("name")
            if not isinstance(name, str):
                continue
            call_id = valid_id(call.get("id")) or stable(upstream, index)
            output += self.event(ctx, row, "tool.started", {"callId": call_id, "tool": name}, call_id, turn_id=native_turn)
            if name == "ask_question":
                output += self.event(ctx, row, "task.updated", {"state": "WAITING_USER", "callId": call_id}, call_id, turn_id=native_turn)
            if name == "update_steps":
                args = call.get("args")
                args = obj(json.loads(args)) if isinstance(args, str) else obj(args)
                plan = args.get("steps")
                if isinstance(plan, str):
                    plan = json.loads(plan)
                if plan := steps(plan, ctx.get("labels")):
                    output += self.event(ctx, row, "plan.updated", {"steps": plan}, call_id, turn_id=native_turn)
        if not output and row.get("status") == "RUNNING" and kind in ("GENERIC", "PLANNER_RESPONSE"):
            state = "THINKING" if kind == "PLANNER_RESPONSE" else "WORKING"
            output += self.event(ctx, row, "task.updated", {"state": state})
        return output


ADAPTERS = (Codex, Claude, Antigravity)


def scan_all(adapters, store, notify):
    for adapter in adapters:
        try:
            adapter.scan(store, notify)
        except (OSError, sqlite3.Error, ValueError, BudgetError):
            store.status(adapter.id, "DEGRADED", [])
    notify()
