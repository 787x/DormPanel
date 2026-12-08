"""Passive providers. Raw log lines never enter SQLite or the wire protocol."""
import hashlib
import json
import os
from datetime import datetime
from itertools import islice
from pathlib import Path
import sqlite3

from .protocol import clock, identifier, stable
from .store import BudgetError

CHUNK = 256 * 1024
MAX_FILES = 2048


def obj(value):
    return value if isinstance(value, dict) else {}


def valid_id(value):
    try:
        return identifier(value)
    except ValueError:
        return None


def pseudonym(value):
    return stable(value) if isinstance(value, str) and value else None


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
        self.next_file = 0

    def scan(self, store, notify):
        if not self.enabled:
            store.status(self.id, "DISABLED", [])
            return
        roots = self.root
        if not roots.is_dir():
            store.status(self.id, "UNAVAILABLE", [])
            return
        paths = sorted(islice((p for p in roots.glob(self.pattern) if not p.is_symlink()), MAX_FILES + 1))
        if not paths:
            store.status(self.id, "UNAVAILABLE", [])
            return
        if len(paths) > MAX_FILES:
            store.status(self.id, "BUDGET", [])
            return
        index = self.next_file
        selected = (paths[index:] + paths[:index])[:16]
        self.next_file = (index + len(selected)) % len(paths)
        degraded = False
        for path in selected:
            try:
                degraded |= self.tail(path, store, notify)
            except OSError:
                degraded = True
        store.status(self.id, "PARTIAL" if degraded else "OBSERVING", self.capabilities)

    def tail(self, path, store, notify):
        key = stable(self.id, str(path.resolve()))
        emitted = False
        with path.open("rb") as file, store.tx() as db:
            stat = os.fstat(file.fileno())
            if not path.resolve().is_relative_to(self.root.resolve()):
                return True
            inode = [stat.st_dev, stat.st_ino]
            previous = db.execute("SELECT body FROM sources WHERE id=?", (key,)).fetchone()
            cursor = json.loads(previous[0]) if previous else {}
            offset = cursor.get("offset", 0)
            file.seek(max(0, offset - 128))
            signature = hashlib.sha256(file.read(min(offset, 128))).hexdigest()
            if cursor.get("inode") != inode or offset > stat.st_size or cursor.get("signature") != signature:
                cursor = {"inode": inode, "offset": 0, "baseline": stat.st_size, "context": {}, "skip": False}
                offset = 0
            if self.id == "antigravity":
                cursor["context"]["session"] = valid_id(path.relative_to(self.root).parts[0])
            file.seek(offset)
            chunk = file.read(CHUNK)
            index = 0
            processed = 0
            degraded = cursor.get("bad", False)
            while index < len(chunk) and processed < 256:
                newline = chunk.find(b"\n", index)
                if newline < 0:
                    if len(chunk) == CHUNK:
                        index = len(chunk)
                        cursor["skip"] = degraded = True
                    break
                row_start = offset + index
                row = chunk[index:newline]
                processed += 1
                index = newline + 1
                if cursor["skip"]:
                    cursor["skip"] = False
                    continue
                try:
                    record = json.loads(row)
                    events = self.project(obj(record), cursor["context"])
                except (ValueError, RecursionError, TypeError, KeyError, AttributeError):
                    degraded = True
                    continue
                origin = "backfill" if row_start < cursor["baseline"] else "live"
                for raw in events:
                    try:
                        emitted |= store.ingest(db, raw, self.id, self.id, origin, "observed") is not None
                    except ValueError:
                        degraded = True
            cursor["offset"] = offset + index
            file.seek(max(0, cursor["offset"] - 128))
            cursor["signature"] = hashlib.sha256(file.read(min(cursor["offset"], 128))).hexdigest()
            if cursor["offset"] and not cursor["context"].get("order"):
                degraded = True
            cursor["bad"] = degraded
            db.execute("INSERT OR REPLACE INTO sources VALUES (?,?)", (key, json.dumps(cursor)))
        if emitted:
            notify()
        return degraded

    @staticmethod
    def event(ctx, row, kind, data=None, identity=None, session_only=False, turn_id=None):
        when = event_time(row)
        turn = turn_id or ctx.get("turn")
        if when is None or not ctx.get("session") or (not session_only and not turn):
            return []
        ctx["order"] = ctx.get("order", 0) + 1
        base = {"version": 1, "type": kind, "time": when,
                "order": ctx["order"], "sessionId": ctx["session"],
                "id": stable(ctx["session"], identity or stable(row), kind), "data": data or {}}
        if not session_only:
            base["turnId"] = turn
        return [base]


def steps(items):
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
        output.append({"id": stable(index, title), "status": status if status in allowed else "unknown"})
    return output


class Codex(Adapter):
    id = "codex"
    pattern = "**/rollout-*.jsonl"
    capabilities = ("state", "tools", "plan", "tokens", "files", "waitInput")

    def project(self, row, ctx):
        category, payload = row.get("type"), obj(row.get("payload"))
        kind = payload.get("type")
        if category == "session_meta" and valid_id(payload.get("id")):
            ctx.update(session=payload["id"], project=pseudonym(payload.get("cwd")))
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
                ctx["turnBase"] = ctx.get("lastTotal", 0 if ctx["turnVersion"] == 1 else None)
                return self.event(ctx, row, "task.started",
                                  {"projectId": ctx.get("project"), "modelId": ctx.get("model")}, turn)
            if kind in ("task_complete", "turn_complete") and turn:
                return self.event(ctx, row, "task.failed" if payload.get("error") else "task.completed",
                                  identity=turn, turn_id=turn)
            if kind in ("turn_aborted", "task_aborted") and turn:
                return self.event(ctx, row, "task.cancelled", identity=turn, turn_id=turn)
            if not ctx.get("turn") or (turn and turn != ctx["turn"]):
                return []
            if kind == "user_message":
                return self.event(ctx, row, "task.updated", {"state": "THINKING"})
            if kind == "token_count":
                usage = obj(payload.get("info"))
                total = obj(usage.get("total_token_usage")).get("total_tokens")
                if type(total) is int and total >= 0:
                    ctx["lastTotal"] = total
                    base = ctx.get("turnBase")
                    if base is not None and total >= base:
                        return self.event(ctx, row, "usage.updated",
                                          {"mode": "cumulative", "tokens": total - base})
        if category != "response_item":
            return []
        if kind in ("function_call", "custom_tool_call", "function_call_output", "custom_tool_call_output"):
            call = valid_id(payload.get("call_id"))
            if not call:
                return []
            if kind.endswith("_output"):
                return self.event(ctx, row, "tool.completed", {"callId": call}, call)
            name = payload.get("name")
            result = self.event(ctx, row, "tool.started", {"callId": call, "tool": name}, call)
            if name == "update_plan":
                args = obj(json.loads(payload.get("arguments", "{}")))
                result += self.event(ctx, row, "plan.updated", {"steps": steps(args.get("plan"))}, call)
            if name == "request_user_input":
                result += self.event(ctx, row, "task.updated", {"state": "WAITING_USER", "callId": call}, call)
            if name == "apply_patch" and isinstance(payload.get("input"), str):
                for part in payload["input"].splitlines()[:200]:
                    if part.startswith(("*** Update File: ", "*** Add File: ", "*** Delete File: ")):
                        file_id = pseudonym(part.split(": ", 1)[1])
                        if file_id and result:
                            result[0]["data"].update(fileId=file_id, fileAccess="INTENDED_WRITE")
                            break
            return result
        return []


class Claude(Adapter):
    id = "claude"
    capabilities = ("state", "tools", "tokens", "files", "permissionObservation", "waitInput")

    def project(self, row, ctx):
        session, uid = valid_id(row.get("sessionId")), valid_id(row.get("uuid"))
        if session is None or uid is None or row.get("isSidechain") is True:
            return []
        if ctx.get("session") not in (None, session):
            return []
        ctx["session"] = session
        message = obj(row.get("message"))
        content = message.get("content")
        blocks = content if isinstance(content, list) else []
        results = [obj(block) for block in blocks if obj(block).get("type") == "tool_result"]
        if row.get("type") == "user" and not results and row.get("isMeta") is not True and (
            isinstance(content, str) or any(obj(b).get("type") == "text" for b in blocks)
        ):
            ctx["turn"] = uid
            output = self.event(ctx, row, "task.started", {"projectId": pseudonym(row.get("cwd"))}, uid)
            return self.with_order(output, ctx)
        output = []
        for block in [obj(b) for b in blocks]:
            kind = block.get("type")
            call = valid_id(block.get("tool_use_id" if kind == "tool_result" else "id"))
            if not call:
                continue
            if kind == "tool_use":
                name = block.get("name")
                data = {"callId": call, "tool": name}
                file_id = pseudonym(obj(block.get("input")).get("file_path"))
                if file_id and name in ("Read", "Write", "Edit"):
                    data.update(fileId=file_id, fileAccess="READ" if name == "Read" else "INTENDED_WRITE")
                output += self.event(ctx, row, "tool.started", data, call)
            if kind == "tool_result":
                output += self.event(ctx, row, "tool.completed",
                                     {"callId": call, "error": block.get("is_error") is True}, call)
        usage = obj(message.get("usage"))
        numbers = [usage.get("input_tokens"), usage.get("output_tokens")]
        # Streaming records can repeat message IDs with revised counts. No delta is reported
        # until a final stop reason exists.
        if message.get("stop_reason") and valid_id(message.get("id")) and all(type(n) is int for n in numbers):
            output += self.event(ctx, row, "usage.updated", {"mode": "delta", "tokens": sum(numbers)}, message["id"])
        if message.get("stop_reason") == "end_turn":
            output += self.event(ctx, row, "task.completed", identity=ctx.get("turn"))
        return self.with_order(output, ctx)

    @staticmethod
    def with_order(events, context):
        for event in events:
            base = event["time"] * 1000
            if context.get("orderTime") != base:
                context["orderTime"], context["orderTie"] = base, 0
            event["order"] = base + context["orderTie"]
            context["orderTie"] = min(749, context["orderTie"] + 1)
        return events


class Antigravity(Adapter):
    id = "antigravity"
    pattern = "*/.system_generated/logs/transcript.jsonl"
    capabilities = ("state", "tools", "plan", "waitInput")

    def project(self, row, ctx):
        kind = row.get("type")
        upstream = valid_id(row.get("id")) or stable(row)
        if kind == "USER_INPUT" and row.get("source") == "USER_EXPLICIT":
            ctx["turn"] = upstream
            ctx["waiting"] = False
            return self.event(ctx, row, "task.started", identity=upstream)
        if kind in ("task_complete", "completed", "error"):
            return self.event(ctx, row, "task.failed" if kind == "error" else "task.completed", identity=upstream)
        calls = row.get("tool_calls")
        if kind == "PLANNER_RESPONSE" and row.get("source") == "MODEL" and row.get("status") == "DONE" and (
            not calls and isinstance(row.get("content"), str) and row["content"].strip() and not ctx.get("waiting")
        ):
            return self.event(ctx, row, "task.completed", identity=upstream)
        output = []
        for index, call in enumerate(calls[:16] if isinstance(calls, list) else []):
            call = obj(call)
            name = call.get("name")
            if not isinstance(name, str):
                continue
            call_id = valid_id(call.get("id")) or stable(upstream, index)
            output += self.event(ctx, row, "tool.started", {"callId": call_id, "tool": name}, call_id)
            if name == "ask_question":
                ctx["waiting"] = True
                output += self.event(ctx, row, "task.updated", {"state": "WAITING_USER", "callId": call_id}, call_id)
            if name == "update_steps":
                args = call.get("args")
                args = obj(json.loads(args)) if isinstance(args, str) else obj(args)
                plan = args.get("steps")
                if isinstance(plan, str):
                    plan = json.loads(plan)
                if plan := steps(plan):
                    output += self.event(ctx, row, "plan.updated", {"steps": plan}, call_id)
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
