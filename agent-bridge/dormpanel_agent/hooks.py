"""Optional Claude Code observation hooks with bounded, fail-open reporting."""
import json
import os
from pathlib import Path
import shlex
import sys
import tempfile

from .adapters import filename, obj, pseudonym, valid_id
from .protocol import encode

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


def observation(values, labels=False):
    hook = values.get("hook_event_name")
    kind = event_types.get(hook) if isinstance(hook, str) else None
    session = valid_id(values.get("session_id"))
    if not session or kind is None:
        return None
    call = valid_id(values.get("tool_use_id"))
    prompt = valid_id(values.get("prompt_id"))
    if not kind.startswith("session.") and not (call or prompt):
        return None
    data = {}
    if kind.startswith(("tool.", "approval.")):
        if not call and kind != "approval.requested":
            return None
        name = values.get("tool_name")
        if not isinstance(name, str):
            name = None
        data.update(callId=call, tool=name, error=hook in ("PostToolUseFailure", "PermissionDenied"))
        path = obj(values.get("tool_input")).get("file_path")
        if (file_id := pseudonym(path)) and kind == "tool.started" and name in ("Read", "Write", "Edit"):
            data.update(fileId=file_id, fileAccess="READ" if name == "Read" else "INTENDED_WRITE")
            if labels:
                data["fileLabel"] = filename(path)
    if hook == "Notification":
        if values.get("notification_type") != "idle_prompt":
            return None
        data["state"] = "WAITING_USER"
    return {"sessionId": session, "promptId": prompt, "callId": call, "type": kind, "data": data}


def report(home, config, payload):
    from .cli import send
    if len(payload) > 1024 * 1024:
        return
    values = obj(json.loads(payload))
    if event := observation(values, config.get("publicLabels") is True):
        send(home, config, "claude-hook", encode(event).encode("ascii"))
