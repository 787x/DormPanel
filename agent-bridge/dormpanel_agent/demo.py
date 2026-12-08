"""Deterministic events through the production transaction and publication path."""
from .protocol import clock, stable

CAPABILITIES = ["state", "tools", "plan", "tokens", "waitInput", "permissionObservation"]

STAGES = (
    ("task.started", {}), ("task.updated", {"state": "UNKNOWN"}),
    ("plan.updated", {"steps": [{"id": "prepare", "status": "in_progress", "title": "Prepare demo input"}]}),
    ("tool.started", {"callId": "demo", "tool": "Read", "fileId": "demo-notes",
                       "fileAccess": "READ", "fileLabel": "notes.md"}),
    ("approval.requested", {"callId": "demo", "tool": "Read"}),
    ("approval.resolved", {"callId": "demo", "tool": "Read"}),
    ("task.updated", {"state": "WAITING_USER"}),
    ("usage.updated", {"mode": "cumulative", "tokens": 123}),
)


def advance(store, tick):
    cycle, phase = divmod(tick, len(STAGES) + 1)
    if phase == 1:
        store.status("antigravity", "UNAVAILABLE", [])
    elif phase == 2:
        store.status("antigravity", "DEMO", CAPABILITIES)
    with store.tx() as db:
        boot = store.meta(db, "boot")
        for index, provider in enumerate(("codex", "claude", "antigravity", "custom")):
            kind, data = (STAGES[phase] if phase < len(STAGES) else
                          (("task.completed", "task.failed", "task.cancelled", "task.completed")[index], {}))
            turn = f"turn-{boot}-{cycle}"
            raw = {"version": 1, "id": stable(turn, phase, provider), "type": kind,
                   "sessionId": "demo-session", "turnId": turn, "order": phase + 1,
                   "data": {"projectId": "demo", "projectLabel": "Demo project",
                            "taskTitle": "Inspect the demo project", **data}, "time": clock()}
            store.ingest(db, raw, provider, "demo", display=True)
            store.ingest(db, raw, provider, "demo", display=True)
