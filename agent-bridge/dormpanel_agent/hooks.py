"""Optional Claude Code observation hooks with bounded, fail-open reporting."""
import json
import os
from pathlib import Path
import shlex
import sys
import tempfile

from .adapters import obj, pseudonym, valid_id
from .protocol import clock, encode, stable

event_types = {
    "SessionStart": "session.started", "SessionEnd": "session.ended",
    "UserPromptSubmit": None, "PreToolUse": "tool.started", "PostToolUse": "tool.completed",
    "PostToolUseFailure": "tool.completed", "PermissionRequest": "approval.requested",
    "PermissionDenied": "approval.resolved",
    "Notification": "task.updated", "Stop": "task.completed", "StopFailure": "task.failed",
}


def manage(home, settings, action, store):
    from .cli import private_write
    command = shlex.join([Path(sys.executable).as_posix(), "-m", "dormpanel_agent.cli", "--home",
                          home.as_posix(), "claude-event"])
    existed = settings.exists()
    original = settings.read_bytes() if existed else None
    config = json.loads(original) if existed else {}
    hooks = config.get("hooks", {})
    if not isinstance(hooks, dict):
        raise ValueError("invalid hook settings")
    found = []
    for event in event_types:
        groups = hooks.get(event, [])
        if not isinstance(groups, list):
            raise ValueError("invalid hook groups")
        matching = [group for group in groups if isinstance(group, dict) and
                    group == {"hooks": [{"type": "command", "command": command, "timeout": 2}]}]
        if matching:
            found.append(event)
        if action == "install" and not matching:
            hooks[event] = groups + [{"hooks": [{"type": "command", "command": command, "timeout": 2}]}]
        if action == "uninstall" and matching:
            remaining = [group for group in groups if group not in matching]
            if remaining:
                hooks[event] = remaining
            else:
                hooks.pop(event)
    secret = home / "claude-hook.publisher"
    if action == "check":
        return {"configured": sorted(found), "publisher": secret.is_file()}
    if action == "install" and not secret.exists():
        private_write(secret, store.publisher("claude-hook").encode("ascii"))
    if (action == "install" and len(found) != len(event_types)) or (action == "uninstall" and found):
        if hooks or "hooks" in config:
            config["hooks"] = hooks
        settings.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=settings.parent, delete=False) as temporary:
            temporary_path = Path(temporary.name)
            temporary.write(json.dumps(config, ensure_ascii=False, indent=2).encode("utf-8"))
        try:
            if (settings.read_bytes() if settings.exists() else None) != original:
                raise ValueError("settings modified during installation")
            os.replace(temporary_path, settings)
        finally:
            temporary_path.unlink(missing_ok=True)
    if action == "uninstall":
        with store.tx() as db:
            db.execute("DELETE FROM publishers WHERE id='claude-hook'")
        secret.unlink(missing_ok=True)
    return {"configured": sorted(event_types) if action == "install" else []}


def anchor(transcript, root, session):
    path = Path(transcript).resolve()
    if not path.is_relative_to(root.resolve()) or path.suffix != ".jsonl":
        return None
    with path.open("rb") as file:
        size = file.seek(0, os.SEEK_END)
        file.seek(max(0, size - 128 * 1024))
        lines = file.read(128 * 1024).splitlines()
    for line in reversed(lines):
        try:
            row = obj(json.loads(line))
        except (ValueError, RecursionError):
            continue
        if row.get("sessionId") != session or row.get("type") != "user" or row.get("isMeta") or row.get("isSidechain"):
            continue
        content = obj(row.get("message")).get("content")
        kinds = {obj(block).get("type") for block in content if isinstance(obj(block).get("type"), str)} if isinstance(content, list) else set()
        if isinstance(content, str) or ("text" in kinds and "tool_result" not in kinds):
            return valid_id(row.get("uuid"))
    return None


def report(home, config, payload):
    from .cli import send
    if len(payload) > 1024 * 1024:
        return
    values = obj(json.loads(payload))
    hook = values.get("hook_event_name")
    kind = event_types.get(hook)
    session = valid_id(values.get("session_id"))
    if not session or kind is None:
        return
    now = clock()
    data = {}
    raw = {"version": 1, "type": kind, "time": now, "order": now * 1000 + 750,
           "sessionId": session, "data": data}
    if not kind.startswith("session."):
        transcript, base = values.get("transcript_path"), config["adapters"].get("claude")
        turn = anchor(transcript, Path(base), session) if isinstance(transcript, str) and base else None
        if not turn:
            return
        raw["turnId"] = turn
    if kind.startswith(("tool.", "approval.")):
        call = valid_id(values.get("tool_use_id"))
        if not call and kind != "approval.requested":
            return
        name = values.get("tool_name")
        data.update(callId=call, tool=name, error=hook in ("PostToolUseFailure", "PermissionDenied"))
        file_id = pseudonym(obj(values.get("tool_input")).get("file_path"))
        if file_id and kind == "tool.started" and name in ("Read", "Write", "Edit"):
            data.update(fileId=file_id, fileAccess="READ" if name == "Read" else "INTENDED_WRITE")
    if hook == "Notification":
        if values.get("notification_type") != "idle_prompt":
            return
        data["state"] = "WAITING_USER"
    # Native tool and Stop observations share their IDs with transcript observations.
    key = data.get("callId") or (raw.get("turnId") if kind == "task.completed" else None)
    raw["id"] = stable(session, key or stable(hook, now), kind)
    send(home, config, "claude-hook", encode(raw).encode("ascii"))
