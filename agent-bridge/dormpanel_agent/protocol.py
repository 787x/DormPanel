"""Wire limits and the allowlisted event envelope."""
import hashlib
import json
import re
import time

VERSION = 1
MAX_INPUT = 16_384
MAX_ACTIVE = 64
MAX_ALERTS = 128
MAX_ACTIVITY = 12
WINDOW = 2048
TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}
STATES = TERMINAL | {"IDLE", "THINKING", "WORKING", "WAITING_USER", "UNKNOWN"}
OUTCOME = dict(zip(("task.completed", "task.failed", "task.cancelled"),
                   ("COMPLETED", "FAILED", "CANCELLED")))
TASK_EVENTS = set(OUTCOME) | {
    "task.started", "task.updated", "tool.started", "tool.completed",
    "plan.updated", "usage.updated", "approval.requested", "approval.resolved",
}
SESSION_EVENTS = {"session.started", "session.updated", "session.ended"}
IDENTIFIER = re.compile(r"[a-zA-Z0-9_.:-]{1,128}\Z")
MAX_NUMBER = 9_007_199_254_740_991
TOOLS = frozenset({
    "Read", "Write", "Edit", "Bash", "Grep", "Glob", "AskUserQuestion",
    "exec_command", "apply_patch", "update_plan", "request_user_input",
    "read_file", "write_file", "run_command", "ask_question", "update_steps",
})


def clock():
    return time.time_ns() // 1_000_000


def encode(value):
    return json.dumps(value, ensure_ascii=True, separators=(",", ":"), allow_nan=False)


def stable(*parts):
    return hashlib.sha256(encode(parts).encode("ascii")).hexdigest()


def integer(value, minimum=0):
    if type(value) is not int or not minimum <= value <= MAX_NUMBER:
        raise ValueError("invalid integer")
    return value


def identifier(value):
    if not isinstance(value, str) or not IDENTIFIER.fullmatch(value):
        raise ValueError("invalid identifier")
    return value


def validate_tree(value, depth=0):
    if depth > 8:
        raise ValueError("JSON depth")
    if isinstance(value, dict):
        if len(value) > 32 or any(len(k) > 64 for k in value):
            raise ValueError("JSON fields")
        for item in value.values():
            validate_tree(item, depth + 1)
    elif isinstance(value, list):
        if len(value) > 64:
            raise ValueError("JSON items")
        for item in value:
            validate_tree(item, depth + 1)
    elif isinstance(value, str) and len(value) > 256:
        raise ValueError("JSON string")


def decode(raw):
    if len(raw) > MAX_INPUT:
        raise ValueError("JSON size")
    value = json.loads(raw, parse_constant=lambda _: integer(None))
    validate_tree(value)
    if not isinstance(value, dict):
        raise ValueError("expected JSON object")
    return value


def normalize(raw, host, provider, source, origin="live", confidence="reported"):
    """Provider and source are supplied by the authenticated caller, never JSON."""
    allowed = {"version", "id", "type", "sessionId", "turnId", "taskKey", "time", "order", "data"}
    if set(raw) - allowed or integer(raw.get("version")) != VERSION:
        raise ValueError("invalid envelope")
    kind = raw.get("type")
    if not isinstance(kind, str) or kind not in TASK_EVENTS | SESSION_EVENTS:
        raise ValueError("invalid event type")
    session = identifier(raw.get("sessionId"))
    upstream = identifier(raw.get("id"))
    data = raw.get("data", {})
    if not isinstance(data, dict):
        raise ValueError("invalid event data")
    projected = {}
    for field in ("projectId", "modelId", "providerVersion"):
        if field in data:
            projected[field] = None if data[field] is None else identifier(data[field])
    if kind in TASK_EVENTS:
        turn = identifier(raw.get("turnId"))
        task = identifier(raw.get("taskKey", turn))
        task_id = stable(host, provider, source, session, turn, task)
    else:
        turn = task = task_id = None
    if kind == "task.updated":
        state = data.get("state")
        if not isinstance(state, str) or state not in STATES - TERMINAL:
            raise ValueError("invalid task state")
        projected["state"] = state
        if state == "WAITING_USER" and data.get("callId") is not None:
            projected["callId"] = identifier(data["callId"])
    if kind in {"tool.started", "tool.completed", "approval.requested", "approval.resolved"}:
        projected["callId"] = identifier(data["callId"]) if data.get("callId") is not None else None
        name = data.get("tool")
        projected["tool"] = name if isinstance(name, str) and name in TOOLS else None
        projected["error"] = data.get("error") is True
        access = data.get("fileAccess")
        if access in ("READ", "INTENDED_WRITE", "REPORTED_WRITE"):
            projected["fileAccess"] = access
            projected["fileId"] = identifier(data["fileId"])
    if kind == "plan.updated":
        steps = data.get("steps")
        if not isinstance(steps, list) or len(steps) > 16:
            raise ValueError("invalid plan")
        projected["steps"] = []
        for step in steps:
            if not isinstance(step, dict) or step.get("status") not in (
                "pending", "in_progress", "completed", "failed", "skipped", "unknown"
            ):
                raise ValueError("invalid step")
            projected["steps"].append({"id": identifier(step.get("id")), "status": step["status"]})
    if kind == "usage.updated":
        if data.get("mode") not in ("cumulative", "delta"):
            raise ValueError("invalid usage mode")
        projected.update(mode=data["mode"], tokens=integer(data["tokens"]))
    return {
        "version": VERSION, "eventId": stable(host, provider, source, upstream),
        "providerEventId": upstream, "type": kind, "hostId": host, "provider": provider,
        "source": source, "sessionId": session, "sessionKey": stable(host, provider, source, session),
        "turnId": turn, "taskKey": task, "taskId": task_id, "time": integer(raw.get("time")),
        "sourceOrder": integer(raw.get("order"), 1), "origin": origin,
        "confidence": confidence, "data": projected,
    }


def reduce_task(previous, event, boot):
    kind, data = event["type"], event["data"]
    if previous is None and kind != "task.started":
        return None
    order = event["sourceOrder"]
    if previous is not None:
        if order <= previous["startedOrder"] or kind == "task.started":
            return None
        if previous["state"] in TERMINAL and kind not in {"usage.updated", "tool.started", "tool.completed"}:
            return None
        if kind == "usage.updated" and data["mode"] == "cumulative" and order <= previous.get("usageOrder", 0):
            return None
        if kind == "plan.updated" and order <= previous.get("planOrder", 0):
            return None
        if order <= previous["sourceOrder"] and kind not in (
            set(OUTCOME) | {"usage.updated", "plan.updated", "tool.started", "tool.completed"}
        ):
            return None
    if previous is None:
        previous = {key: event[key] for key in ("taskId", "hostId", "provider", "sessionId",
                                               "sessionKey", "turnId", "taskKey")}
        previous.update(state="THINKING", startedOrder=order, startedAt=event["time"], endedAt=None, wait=None,
                        waitCallId=None, waitingSince=None, waitingMs=None, tokens=None, usageMode=None,
                        toolCalls=None, plan=None, activity=[], files=[], verification="UNKNOWN",
                        projectId=None, modelId=None, providerVersion=None, action=None)
    task = previous.copy()
    timestamp = max(event["time"], task["startedAt"])
    newest = order > task.get("sourceOrder", 0)
    task.update(sourceOrder=max(order, task.get("sourceOrder", 0)),
                updatedAt=max(timestamp, task.get("updatedAt", timestamp)))
    if (newest and kind != "usage.updated") or kind in OUTCOME:
        task.update(origin=event["origin"], confidence=event["confidence"])
    if (newest and kind != "usage.updated") or kind in OUTCOME:
        task["fresh"] = event["origin"] == "live"
        task["boot"] = boot
    for field in ("projectId", "modelId", "providerVersion"):
        if field in data:
            task[field] = data[field]
    if kind in OUTCOME:
        task.update(state=OUTCOME[kind], endedAt=timestamp, wait=None, waitCallId=None, action=None)
    elif kind == "task.updated":
        state = data["state"]
        task.update(state=state, wait="INPUT" if state == "WAITING_USER" else None, waitCallId=data.get("callId"))
    elif kind == "approval.requested":
        task.update(state="WAITING_USER", wait="PERMISSION", waitCallId=data["callId"])
    elif newest and task["state"] not in TERMINAL and kind in ("tool.started", "tool.completed", "approval.resolved"):
        matching_call = task.get("waitCallId") is not None and task["waitCallId"] == data["callId"]
        resumed = matching_call and (task["wait"] == "PERMISSION" or kind == "tool.completed")
        if task["wait"] is None or resumed:
            task.update(state="WORKING", wait=None, waitCallId=None, action=data["tool"])
        elif task["wait"] == "PERMISSION" and kind == "approval.resolved" and task.get("waitCallId") is None:
            task.update(state="WORKING", wait=None, waitCallId=None, action=data["tool"])
    if task["wait"] is not None and task["waitingSince"] is None:
        task["waitingSince"] = timestamp
    if task["wait"] is None and task["waitingSince"] is not None:
        task["waitingMs"] = (task["waitingMs"] or 0) + max(0, timestamp - task["waitingSince"])
        task["waitingSince"] = None
    if kind == "plan.updated":
        task["plan"] = data["steps"]
        task["planOrder"] = order
    if kind == "usage.updated" and task["usageMode"] in (None, data["mode"]):
        task["usageMode"] = data["mode"]
        task["usageOrder"] = max(order, task.get("usageOrder", 0))
        base = task["tokens"] or 0
        task["tokens"] = min(MAX_NUMBER, base + data["tokens"]) if data["mode"] == "delta" else max(base, data["tokens"])
    if kind.startswith("tool.") or kind.startswith("approval."):
        activity = {"type": kind, "time": timestamp, **data}
        task["activity"] = (task["activity"] + [activity])[-MAX_ACTIVITY:]
        if kind == "tool.started":
            task["toolCalls"] = (task["toolCalls"] or 0) + 1
        if "fileId" in data:
            file = {"id": data["fileId"], "access": data["fileAccess"]}
            task["files"] = ([item for item in task["files"] if item != file] + [file])[-MAX_ACTIVITY:]
    return task
