"""Wire limits and the allowlisted event envelope."""
import hashlib
import json
import re
import time
import unicodedata

VERSION = 1
MAX_INPUT = 16_384
MAX_ACTIVE = 64
MAX_ALERTS = 128
MAX_ACTIVITY = 12
MAX_REQUESTS = 8
DISPLAY_FIELDS = ('projectLabel', 'taskTitle', 'actionLabel', 'resultSummary')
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


def display_text(value, limit=96):
    if not isinstance(value, str):
        return None
    # Formatting controls and line breaks are excluded. This is a length/shape limit,
    # not a secret detector. Only opt-in native fields are eligible.
    cleaned = "".join(c if not unicodedata.category(c).startswith("C") else " " for c in value[:512])
    return " ".join(cleaned.split())[:limit] or None


def normalize(raw, host, provider, source, origin="live", confidence="reported", *, display=False):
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
    if display:
        for field in DISPLAY_FIELDS:
            if text := display_text(data.get(field)):
                projected[field] = text
    for field in ("projectId", "modelId", "providerVersion"):
        if field in data:
            projected[field] = None if data[field] is None else identifier(data[field])
    if kind in TASK_EVENTS:
        turn = identifier(raw.get("turnId"))
        task = identifier(raw.get("taskKey", turn))
        task_id = stable(host, provider, source, session, turn, task)
    else:
        turn = task = task_id = None
    if provider == "codex" and kind == "task.started" and data.get("tokenCounterBase") is not None:
        projected["tokenCounterBase"] = integer(data["tokenCounterBase"])
    if kind == "task.updated":
        state = data.get("state")
        if not isinstance(state, str) or state not in STATES - TERMINAL:
            raise ValueError("invalid task state")
        projected["state"] = state
        if state == "WAITING_USER" and data.get("callId") is not None:
            projected["callId"] = identifier(data["callId"])
    if kind in {"tool.started", "tool.completed", "approval.requested", "approval.resolved"}:
        projected["callId"] = identifier(data["callId"]) if data.get("callId") is not None else None
        if kind == "tool.completed" and "requestKind" in data:
            request_kind = data["requestKind"]
            if request_kind not in ("INPUT", "PERMISSION") or projected["callId"] is None:
                raise ValueError("invalid tool resolution identity")
            projected["requestKind"] = request_kind
        name = data.get("tool")
        projected["tool"] = name if isinstance(name, str) and name in TOOLS else None
        projected["error"] = data.get("error") is True
        access = data.get("fileAccess")
        if access in ("READ", "INTENDED_WRITE", "REPORTED_WRITE"):
            projected["fileAccess"] = access
            projected["fileId"] = identifier(data["fileId"])
            if display and (label := display_text(data.get("fileLabel"))):
                projected["fileLabel"] = label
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
            item = {"id": identifier(step.get("id")), "status": step["status"]}
            if display and (title := display_text(step.get("title"))):
                item["title"] = title
            projected["steps"].append(item)
    if kind == "usage.updated":
        if data.get("mode") not in ("cumulative", "delta"):
            raise ValueError("invalid usage mode")
        projected.update(mode=data["mode"], tokens=integer(data["tokens"]))
        if source == "managed" and data.get("partial") is True:
            projected["partial"] = True
        if provider == "codex" and data.get("sessionCounter") is True:
            projected["sessionCounter"] = True
            if data.get("baselineInvalidated") is True:
                projected["baselineInvalidated"] = True
            if data.get("zeroEvidence") is True:
                projected["zeroEvidence"] = True
    return {
        "version": VERSION, "eventId": stable(host, provider, source, upstream),
        "providerEventId": upstream, "type": kind, "hostId": host, "provider": provider,
        "source": source, "sessionId": session, "sessionKey": stable(host, provider, source, session),
        "turnId": turn, "taskKey": task, "taskId": task_id, "time": integer(raw.get("time")),
        "sourceOrder": integer(raw.get("order"), 1), "origin": origin,
        "confidence": confidence, "data": projected,
    }


def request_key(request):
    return request["requestId"], request["kind"]


def requested_kind(event):
    if event["type"] == "approval.requested":
        return "PERMISSION"
    if event["type"] == "task.updated" and event["data"].get("state") == "WAITING_USER":
        return "INPUT"
    return None


def resolved_kind(event, requests=()):
    if event["type"] == "approval.resolved":
        return "PERMISSION"
    if event["type"] == "tool.completed":
        if kind := event["data"].get("requestKind"):
            return kind
        call = event["data"].get("callId")
        matches = {r["kind"] for r in requests if r["requestId"] == call and not r["ambiguous"] and
                   (event.get("orderBasis") == "requestIdentity" or r["order"] <= event["sourceOrder"])}
        if len(matches) == 1:
            return next(iter(matches))
    return None


def account_wait(task, timestamp, partial=False):
    start = task.get("waitingSince")
    if task.get("wait") is not None:
        if start is None:
            task["waitingSince"] = timestamp
    elif start is not None:
        task["waitingMs"] = (task.get("waitingMs") or 0) + max(0, timestamp - start)
        task["waitingSince"] = None
        if partial:
            task["waitingPartial"] = True


def reduce_task(previous, event, boot, *, duplicate_tool=False, completed_tool=False):
    kind, data = event["type"], event["data"]
    if previous is None and kind != "task.started":
        return None
    order = event["sourceOrder"]
    independent = event.get("orderBasis") == "requestIdentity"
    invalidated = kind == "usage.updated" and data.get("baselineInvalidated")
    if previous is not None and invalidated:
        return dict(previous, tokens=None, tokensPartial=False, sessionCounterBroken=True)
    if previous is not None:
        late_resolution = kind == "approval.resolved" and any(
            request_key(r) == (data["callId"], "PERMISSION") and (independent or r["order"] <= order) for r in previous.get("requests", [])
        )
        if order <= previous["startedOrder"] or kind == "task.started":
            return None
        if previous["state"] in TERMINAL and kind not in {"usage.updated", "tool.started", "tool.completed"}:
            return None
        if kind == "usage.updated" and data["mode"] == "cumulative" and order <= previous.get("usageOrder", 0):
            return None
        if kind == "plan.updated" and order <= previous.get("planOrder", 0):
            return None
        if order <= previous["sourceOrder"] and not independent and not late_resolution and kind not in (
            set(OUTCOME) | {"usage.updated", "plan.updated", "tool.started", "tool.completed"}
        ):
            return None
    if previous is None:
        previous = {key: event[key] for key in ("taskId", "hostId", "provider", "sessionId",
                                               "sessionKey", "turnId", "taskKey")}
        if "tokenCounterBase" in data:
            previous["tokenCounterBase"] = data["tokenCounterBase"]
        previous.update(state="THINKING", startedOrder=order, startedAt=event["time"], endedAt=None, wait=None,
                        waitCallId=None, waitingSince=None, waitingMs=None, tokens=None, usageMode=None,
                        toolCalls=None, plan=None, activity=[], files=[], verification="UNKNOWN",
                        projectId=None, modelId=None, providerVersion=None, action=None)
        if event["source"] == "managed" and event["provider"] in ("codex", "claude"):
            previous["managed"] = True
    task = previous.copy()
    task["requests"] = [r.copy() for r in task.get("requests", [])]
    task["resolvedRequests"] = list(task.get("resolvedRequests", []))
    if task.get("wait") and not task["requests"] and "requests" not in previous:
        key = task.get("waitCallId") or "unidentified-" + task["wait"].lower()
        task["requests"] = [{"requestId": key, "kind": task["wait"], "ambiguous": not task.get("waitCallId"),
                             "order": task["sourceOrder"]}]
    provisional = independent and kind.startswith("tool.")
    timestamp = max(task.get("updatedAt", task["startedAt"]) if provisional else event["time"], task["startedAt"])
    newest = not independent and order > task.get("sourceOrder", 0)
    task.update(sourceOrder=max(order if not independent else 0, task.get("sourceOrder", 0)),
                updatedAt=max(timestamp, task.get("updatedAt", timestamp)))
    execution_evidence = newest and not completed_tool and task["state"] not in TERMINAL
    if (execution_evidence and kind != "usage.updated") or kind in OUTCOME:
        task.update(origin=event["origin"], confidence=event["confidence"])
    if (execution_evidence and kind != "usage.updated") or kind in OUTCOME:
        if event["origin"] == "live":
            task["observedAt"] = clock()
        task["fresh"] = event["origin"] == "live"
        task["boot"] = boot
    if "logTime" in event:
        task["logTime"] = event["logTime"]
    for field in ("projectId", "modelId", "providerVersion"):
        if field in data:
            task[field] = data[field]
    for field in DISPLAY_FIELDS:
        if field in data and (newest or field not in task):
            task[field] = data[field]

    requests = task["requests"]
    if kind in OUTCOME:
        task.update(state=OUTCOME[kind], endedAt=timestamp, action=None, actionCallId=None)
        requests.clear()
        task["requestsOverflow"] = False
    elif kind == "task.updated" and data["state"] != "WAITING_USER":
        task["state"] = data["state"]
        requests[:] = [r for r in requests if r["kind"] == "PERMISSION"]
    elif kind == "approval.requested" or kind == "task.updated" and data["state"] == "WAITING_USER":
        wait = "PERMISSION" if kind == "approval.requested" else "INPUT"
        call = data.get("callId")
        key = call or "unidentified-" + wait.lower()
        known = any(request_key(r) == (key, wait) for r in requests)
        if not known:
            if len(requests) >= MAX_REQUESTS:
                task["requestsOverflow"] = True
            else:
                requests.append({"requestId": key, "kind": wait, "ambiguous": call is None, "order": order,
                                 "alertEligible": event["origin"] == "live"})
    elif task["state"] not in TERMINAL and kind in ("tool.started", "tool.completed", "approval.resolved"):
        if (not duplicate_tool or data.get("requestKind")) and kind in ("tool.completed", "approval.resolved") and (call := data.get("callId")):
            category = resolved_kind(event, requests)
            eligible = [r for r in requests if request_key(r) == (call, category)
                        and (independent or r["order"] <= order)]
            if eligible:
                requests[:] = [r for r in requests if r not in eligible]
        if (execution_evidence and kind != "approval.resolved") or (not requests and task["state"] == "WAITING_USER"):
            task.update(state="WORKING", action=data["tool"] or task.get("action"),
                        actionCallId=data.get("callId"))
    if requests:
        task.update(state="WAITING_USER", wait=requests[-1]["kind"],
                    waitCallId=None if requests[-1]["ambiguous"] else requests[-1]["requestId"])
    elif task.get("requestsOverflow"):
        task.update(state="UNKNOWN", wait=None, waitCallId=None)
    else:
        task.update(wait=None, waitCallId=None)
    account_wait(task, timestamp, task.get("managed") and
                 (task.get("requestsOverflow") or previous.get("requestsOverflow")))
    if kind == "plan.updated":
        task["plan"] = data["steps"]
        task["planOrder"] = order
    if kind == "usage.updated" and task["usageMode"] in (None, data["mode"]):
        if source := data.get("partial"):
            task["tokensPartial"] = bool(source)
        counter_base = task.get("tokenCounterBase") if data.get("sessionCounter") else 0
        if data.get("sessionCounter"):
            prior = task.get("sessionCounterLast")
            if (prior is not None and data["tokens"] < prior or
                    counter_base is not None and data["tokens"] < counter_base):
                task["sessionCounterBroken"] = True
                task["tokensPartial"] = task["tokens"] is not None
            if prior is None and counter_base is None and data.get("zeroEvidence"):
                task["tokenCounterBase"] = counter_base = 0
            task["sessionCounterLast"] = data["tokens"]
            task["usageOrder"] = max(order, task.get("usageOrder", 0))
            if task.get("sessionCounterBroken"):
                counter_base = None
        if counter_base is not None and data["tokens"] >= counter_base:
            increment = data["tokens"] - counter_base
            task["usageMode"] = data["mode"]
            task["usageOrder"] = max(order, task.get("usageOrder", 0))
            base = task["tokens"] or 0
            task["tokens"] = min(MAX_NUMBER, base + increment) if data["mode"] == "delta" else max(base, increment)
    if kind.startswith("tool.") or kind.startswith("approval."):
        activity = {"type": kind, "time": timestamp, **data}
        if duplicate_tool:
            activities = task["activity"].copy()
            index = next((i for i, item in enumerate(activities) if item["type"] == kind
                          and item.get("callId") == data.get("callId")), None)
            if index is not None:
                known = activities[index]
                merged = dict(known)
                for field, value in data.items():
                    if value is not None and (not independent or known.get(field) is None):
                        merged[field] = value
                merged["error"] = known.get("error", False) or data.get("error", False)
                if not independent:
                    merged["time"] = timestamp
                activities[index] = merged
                task["activity"] = activities
                previous_file = known.get("fileId")
                if previous_file and previous_file != merged.get("fileId") and not any(
                    item.get("fileId") == previous_file for item in activities
                ):
                    task["files"] = [file for file in task["files"] if file["id"] != previous_file]
        else:
            task["activity"] = (task["activity"] + [activity])[-MAX_ACTIVITY:]
            if kind == "tool.started":
                task["toolCalls"] = (task["toolCalls"] or 0) + 1
        if "fileId" in data:
            file = {"id": data["fileId"], "access": data["fileAccess"]}
            if data.get("fileLabel"):
                file["label"] = data["fileLabel"]
            task["files"] = ([item for item in task["files"] if item != file] + [file])[-MAX_ACTIVITY:]
    return task
