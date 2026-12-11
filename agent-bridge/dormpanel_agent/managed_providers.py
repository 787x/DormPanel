"""Official, process-owned managed provider adapters."""
import asyncio
from contextlib import nullcontext
from importlib.metadata import PackageNotFoundError, version
import json
import os
from pathlib import Path
import re
import subprocess

from .managed import MAX_TEXT, REQUEST_TTL, checked_text

SUPPORTED_CODEX = "0.152.0"
SUPPORTED_CLAUDE = "0.2.190"
MAX_FRAME = 2 * 1024 * 1024
RUN_SECONDS = 3600
CODEX_FEATURES = {"hooks": False, "apps": False, "plugins": False,
                  "remote_plugin": False, "skill_mcp_dependency_install": False}


def text_prefix(value, limit=MAX_TEXT):
    return value.encode("utf-8", errors="replace")[:limit].decode("utf-8", errors="ignore")


def provider_tokens(usage, fields):
    values = [usage.get(field) for field in fields]
    known = [value for value in values if type(value) is int and 0 <= value <= 9_007_199_254_740_991]
    return (sum(known), len(known) != len(values)) if known and sum(known) <= 9_007_199_254_740_991 else (None, False)


def claude_questions(inputs):
    try:
        rows = inputs["questions"]
        if not isinstance(rows, list) or not 1 <= len(rows) <= 4:
            return None
        questions = []
        for index, row in enumerate(rows):
            text = checked_text(row["question"], 2_000)
            options = row["options"]
            if not isinstance(options, list) or not 2 <= len(options) <= 4 or type(row["multiSelect"]) is not bool:
                return None
            labels, details = [], []
            for option in options:
                if option.get("preview"):
                    return None
                label = checked_text(option["label"], 300)
                description = checked_text(option["description"], 1_000)
                labels.append(label)
                details.append({"label": label, "description": description})
            if len(set(labels)) != len(labels):
                return None
            questions.append({"id": str(index), "text": text, "options": labels, "details": details,
                              "custom": True, "multiple": row["multiSelect"]})
        return questions if len({row["text"] for row in questions}) == len(questions) else None
    except (KeyError, TypeError, ValueError, AttributeError):
        return None


def claude_answers(inputs, questions, values):
    return {**inputs, "answers": {q["text"]: values[q["id"]] if q["multiple"] else values[q["id"]][0]
                                  for q in questions}}


def command_version(executable):
    result = subprocess.run([str(executable), "--version"], check=True, timeout=5,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            stdin=subprocess.DEVNULL, encoding="utf-8")
    match = re.search(r"\b(\d+\.\d+\.\d+)\b", result.stdout)
    return match[1] if match else None


def load_providers(config):
    providers, diagnostics = {}, {}
    for name, options in config.get("providers", {}).items():
        try:
            if name == "codex":
                executable = Path(options["executable"])
                if (not executable.is_absolute() or not executable.is_file() or
                        os.name == "nt" and executable.suffix.lower() != ".exe"):
                    raise ValueError()
                detected = command_version(executable)
                if detected != SUPPORTED_CODEX or options.get("acceptExecutionBoundary") is not True:
                    diagnostics[name] = {"available": False, "version": detected}
                    continue
                selected = options.get("defaultModel")
                if selected is not None:
                    checked_text(selected, 128)
                approval_policy = options.get("approvalPolicy", "on-request")
                if approval_policy not in ("on-request", "untrusted"):
                    raise ValueError()
                providers[name] = Codex(executable, options.get("structuredInput") is True,
                                        options.get("commandApproval") is True, selected, approval_policy)
            elif name == "claude":
                detected = version("claude-agent-sdk")
                if detected != SUPPORTED_CLAUDE or options.get("acceptExecutionBoundary") is not True:
                    diagnostics[name] = {"available": False, "version": detected}
                    continue
                denied = options.get("denyTools", [])
                if not isinstance(denied, list) or len(denied) > 32:
                    raise ValueError()
                providers[name] = Claude(tuple(checked_text(rule, 256) for rule in denied))
            else:
                raise ValueError("unknown managed provider")
            diagnostics[name] = {"available": True, "version": detected}
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, PackageNotFoundError):
            diagnostics[name] = {"available": False}
    return providers, diagnostics


class ProtocolFailure(Exception):
    pass


class Codex:
    def __init__(self, executable, structured, approve_commands, default_model=None, approval_policy="on-request"):
        self.executable = executable
        self.structured = structured
        self.approve_commands = approve_commands
        self.default_model = default_model
        self.approval_policy = approval_policy
        self.capabilities = {"version": SUPPORTED_CODEX, "create": True, "continue": True, "interrupt": True,
                            "steer": True, "approval": True, "commandApproval": approve_commands, "structuredInput": structured,
                            "models": [], "mode": "workspace-write", "defaultModel": default_model,
                            "approvalPolicy": approval_policy}

    async def open(self, cwd):
        command = [str(self.executable), "app-server", "--listen", "stdio://", "-c", "mcp_servers={}",
                   "-c", "shell_environment_policy.inherit=none", "-c", "web_search=\"disabled\""]
        for name in CODEX_FEATURES:
            command.extend(("--disable", name))
        proc = await asyncio.create_subprocess_exec(*command, cwd=str(cwd), stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL, limit=MAX_FRAME)
        peer = CodexPeer(proc)
        try:
            await peer.rpc("initialize", {"clientInfo": {"name": "dormpanel", "version": "0.1.0"},
                           "capabilities": {"experimentalApi": self.structured}})
            await peer.send({"method": "initialized"})
            return peer
        except BaseException:
            await peer.close()
            raise

    async def discover(self, cwd):
        peer = await self.open(cwd)
        try:
            result = await peer.rpc("model/list", {"limit": 32})
            models = [{"id": row["model"], "efforts": [e["reasoningEffort"] for e in row["supportedReasoningEfforts"]]}
                      for row in result["data"] if not row.get("hidden")]
            self.capabilities["models"] = models
        finally:
            await peer.close()

    async def run(self, execution):
        job = execution.job
        peer = await self.open(job["path"])
        try:
            # Keep MCP servers and optional app features out of the managed runtime.
            startup = {"cwd": str(job["path"]), "approvalPolicy": self.approval_policy, "sandbox": "workspace-write",
                       "config": {"mcp_servers": {}, "features": CODEX_FEATURES,
                                  "web_search": "disabled"}}
            if job["native"]:
                start = await peer.rpc("thread/resume", startup | {"threadId": job["native"], "excludeTurns": True})
            else:
                start = await peer.rpc("thread/start", startup)
            thread = start["thread"]
            if job["native"] and (thread.get("status") or {}).get("type") == "active":
                from .managed import ControlError
                raise ControlError(409, "external_turn_still_observed")
            peer.thread = thread["id"]
            if Path(thread["cwd"]).resolve() != job["path"]:
                raise ProtocolFailure()
            execution.native(peer.thread)
            execution.authorize()
            params = {"threadId": peer.thread, "cwd": str(job["path"]),
                      "approvalPolicy": self.approval_policy,
                      "sandboxPolicy": {"type": "workspaceWrite", "writableRoots": [], "networkAccess": False,
                                        "excludeSlashTmp": True, "excludeTmpdirEnvVar": True}}
            params.update({name: job[name] for name in ("model", "effort") if job[name] is not None})
            if job["model"] is None and self.default_model:
                params["model"] = self.default_model
            accepted = await peer.rpc("turn/start", params, serialize=execution.store.tx,
                before=lambda _: params.update(input=peer.input(execution.input_prompt())))
            peer.turn = accepted["turn"]["id"]
            execution.native(peer.thread, peer.turn)
            execution.handle = peer
            return await asyncio.wait_for(self.consume(peer, execution), RUN_SECONDS)
        finally:
            await peer.close()

    async def consume(self, peer, execution):
        result, tokens = "", None
        draft = ""
        baseline = None if execution.job["native"] else 0
        partial = baseline is None
        requests, items = {}, {}
        try:
            while True:
                frame = await peer.next_frame()
                method, params = frame["method"], frame.get("params") or {}
                native_id = frame.get("id")
                if native_id is not None:
                    if len(requests) >= 8 or native_id in requests:
                        raise ProtocolFailure()
                    worker = asyncio.create_task(self.server_request(peer, execution, native_id, method, params, items))
                    requests[native_id] = worker
                    worker.add_done_callback(peer.check_worker)
                    continue
                if params.get("threadId") != peer.thread:
                    continue
                if method == "serverRequest/resolved":
                    execution.end_request(params.get("requestId"), True)
                    worker = requests.pop(params.get("requestId"), None)
                    if worker is not None and not worker.done():
                        worker.cancel()
                elif method == "turn/started" and params["turn"]["id"] == peer.turn:
                    execution.started(peer.thread, peer.turn)
                elif method == "turn/completed" and params["turn"]["id"] == peer.turn:
                    state = {"completed": "succeeded", "failed": "failed", "interrupted": "cancelled"}.get(
                        params["turn"]["status"], "unknown")
                    return state, result or None, (tokens, partial)
                elif params.get("turnId") != peer.turn:
                    continue
                elif method == "thread/tokenUsage/updated":
                    usage = params.get("tokenUsage") or {}
                    total, _ = provider_tokens(usage.get("total") or {}, ("totalTokens",))
                    last, _ = provider_tokens(usage.get("last") or {}, ("totalTokens",))
                    if baseline is None and total is not None and last is not None and total >= last:
                        baseline = total - last
                    if baseline is not None and total is not None and total >= baseline:
                        tokens = max(tokens or 0, total - baseline)
                    execution.activity()
                elif method == "item/agentMessage/delta":
                    draft = text_prefix(draft + params.get("delta", ""))
                    execution.activity(text_prefix(result + "\n" + draft).lstrip())
                elif method in ("item/commandExecution/outputDelta", "turn/plan/updated"):
                    execution.activity()
                elif method in ("item/started", "item/completed"):
                    item = params["item"]
                    if item["type"] == "agentMessage" and method == "item/completed":
                        result = text_prefix(result + "\n" + item["text"]).lstrip()
                        draft = ""
                        execution.activity(result)
                    if item["type"] in ("commandExecution", "fileChange"):
                        execution.tool(item["id"], "exec_command" if item["type"] == "commandExecution" else "apply_patch",
                                       method == "item/completed")
                    if item["type"] == "fileChange" and method == "item/started" and len(items) < 32:
                        items[item["id"]] = item
        finally:
            for worker in requests.values():
                worker.cancel()
            await asyncio.gather(*requests.values(), return_exceptions=True)
            for native_id in requests:
                execution.end_request(native_id, False)

    async def server_request(self, peer, execution, native_id, method, params, items):
        if params.get("threadId") != peer.thread or params.get("turnId") != peer.turn:
            await peer.reject(native_id)
            return
        receipt = None
        if method == "item/commandExecution/requestApproval":
            command, cwd = params.get("command"), params.get("cwd")
            offered = params.get("availableDecisions") or []
            # A suggested policy amendment is a separate native decision.
            # Require a distinct one-time option and never send the amendment.
            once_available = "accept" in offered if offered or params.get("proposedExecpolicyAmendment") else True
            can_approve = (self.approve_commands and isinstance(command, str) and bool(command) and
                           isinstance(cwd, str) and inside(execution.job["path"], cwd) and
                           not any(params.get(key) for key in ("networkApprovalContext", "additionalPermissions",
                               "proposedNetworkPolicyAmendments")) and once_available)
            context = {"type": "command", "command": command, "directory": cwd,
                       "reason": params.get("reason"), "classification": params.get("kind"),
                       "network": params.get("networkApprovalContext"), "canApprove": can_approve,
                       "oneTimeOnly": True}
            value, receipt = await execution.ask(native_id, "permission", context)
            decline = "cancel" if offered and "decline" not in offered and "cancel" in offered else "decline"
            result = {"decision": "accept" if value is True else decline}
        elif method == "item/fileChange/requestApproval":
            item = items.pop(params["itemId"], {})
            changes = item.get("changes")
            can_approve = (bool(changes) and not params.get("grantRoot") and
                           all(inside(execution.job["path"], change["path"]) and
                               isinstance(change.get("diff"), str) for change in changes))
            value, receipt = await execution.ask(native_id, "permission", {"type": "fileChange",
                "changes": changes, "reason": params.get("reason"), "grantRoot": params.get("grantRoot"),
                "canApprove": can_approve})
            result = {"decision": "accept" if value is True else "decline"}
        elif method == "item/tool/requestUserInput" and self.structured:
            questions = [{"id": q["id"], "text": q["question"], "options": [o["label"] for o in q.get("options") or []],
                          "details": q.get("options"), "custom": q.get("isOther", False) or not q.get("options"),
                          "secret": q.get("isSecret", False), "multiple": False} for q in params["questions"]]
            if not 1 <= len(questions) <= 3 or any(q["secret"] for q in questions):
                await peer.reject(native_id)
                return
            value, receipt = await execution.ask(native_id, "input", {"questions": questions},
                min(params.get("autoResolutionMs") or REQUEST_TTL, REQUEST_TTL))
            result = {"answers": {key: {"answers": values} for key, values in (value or {}).items()}}
        elif method == "item/permissions/requestApproval":
            result = {"permissions": {}, "scope": "turn"}
        else:
            await peer.reject(native_id)
            return
        def authorize(db):
            if receipt and execution.reply_value(native_id, True, receipt, db) is not True:
                result.clear()
                result.update({"answers": {}} if method == "item/tool/requestUserInput" else
                              {"decision": decline if method == "item/commandExecution/requestApproval" else "decline"})
        await peer.send({"id": native_id, "result": result}, before=authorize, serialize=execution.store.tx)


def inside(root, value):
    try:
        path = Path(value)
        return path.is_absolute() and path.resolve().is_relative_to(root)
    except (TypeError, ValueError, OSError):
        return False


class CodexPeer:
    def __init__(self, proc):
        self.proc = proc
        self.sequence = 0
        self.responses = {}
        self.frames = asyncio.Queue(maxsize=32)
        self.reader = asyncio.create_task(self.read())
        self.thread = self.turn = None
        self.writer = asyncio.Lock()

    async def read(self):
        try:
            while raw := await self.proc.stdout.readline():
                frame = json.loads(raw)
                if "method" not in frame and (future := self.responses.get(frame.get("id"))) is not None:
                    if not future.done():
                        future.set_result(frame)
                elif "method" in frame:
                    self.frames.put_nowait(frame)
        except (ValueError, asyncio.QueueFull):
            pass

    async def next_frame(self):
        item = asyncio.create_task(self.frames.get())
        try:
            await asyncio.wait({self.reader, item}, return_when=asyncio.FIRST_COMPLETED)
            if item.done():
                return item.result()
            raise ProtocolFailure()
        finally:
            item.cancel()

    async def send(self, message, before=None, serialize=None):
        async with self.writer:
            with serialize() if serialize else nullcontext() as db:
                if before is not None:
                    before(db)
                self.proc.stdin.write(json.dumps(message, ensure_ascii=True, allow_nan=False).encode("ascii") + b"\n")
            await asyncio.wait_for(self.proc.stdin.drain(), 4)

    async def reject(self, key):
        await self.send({"id": key, "error": {"code": -32601, "message": "Managed client does not support this request"}})

    async def rpc(self, method, params, before=None, serialize=None):
        self.sequence += 1
        rpc_id = self.sequence
        response = asyncio.get_running_loop().create_future()
        self.responses[rpc_id] = response
        try:
            await self.send({"id": rpc_id, "method": method, "params": params}, before, serialize)
            await asyncio.wait({response, self.reader}, timeout=20, return_when=asyncio.FIRST_COMPLETED)
            if response.done() and "result" in response.result():
                return response.result()["result"]
            raise ProtocolFailure()
        finally:
            self.responses.pop(rpc_id, None)

    def check_worker(self, task):
        if not task.cancelled() and task.exception() is not None:
            self.reader.cancel()

    @staticmethod
    def input(text):
        return [{"type": "text", "text": text, "text_elements": []}]

    async def dispatch_control(self, action, text, before, serialize):
        if action == "interrupt":
            await self.rpc("turn/interrupt", {"threadId": self.thread, "turnId": self.turn}, before, serialize)
        else:
            await self.rpc("turn/steer", {"threadId": self.thread, "expectedTurnId": self.turn,
                                         "input": self.input(text)}, before, serialize)

    async def close(self):
        self.reader.cancel()
        await asyncio.gather(self.reader, return_exceptions=True)
        if self.proc.returncode is None:
            try:
                self.proc.stdin.close()
                await asyncio.wait_for(self.proc.wait(), 2)
            except TimeoutError:
                try:
                    self.proc.kill()
                except ProcessLookupError:
                    pass
                await self.proc.wait()


class Claude:
    capabilities = {"version": SUPPORTED_CLAUDE, "create": True, "continue": True, "interrupt": True,
                    "steer": False, "approval": True, "structuredInput": True, "models": [], "mode": "default"}

    def __init__(self, denied=()):
        self.denied = denied

    async def run(self, execution):
        return await asyncio.wait_for(self.session(execution), RUN_SECONDS)

    async def session(self, execution):
        from claude_agent_sdk import (AssistantMessage, ClaudeAgentOptions, ClaudeSDKClient, HookMatcher,
                                     PermissionResultAllow, PermissionResultDeny, ResultMessage, StreamEvent, SystemMessage,
                                     TextBlock, ToolResultBlock, ToolUseBlock, UserMessage)
        from uuid import uuid4

        job = execution.job
        session_id = job["native"] or str(uuid4())
        execution.native(session_id)
        results = []
        tools = {}
        draft = ""

        async def confine_tool(input_data, _tool_use_id, _context):
            name = input_data["tool_name"]
            value = input_data["tool_input"]
            if name == "AskUserQuestion":
                return {}
            if name in ("Read", "Write", "Edit"):
                path = value.get("file_path")
            elif name in ("Glob", "Grep"):
                path = value.get("path") or str(job["path"])
            else:
                path = None
            if isinstance(path, str):
                effective = job["path"] / path
                if inside(job["path"], str(effective)) and ".git" not in {
                    part.casefold() for part in effective.resolve().relative_to(job["path"]).parts
                }:
                    return {}
            return {"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": "deny",
                                           "permissionDecisionReason": "Tool outside the authorized workspace policy"}}

        async def permission(name, inputs, context):
            native = getattr(context, "tool_use_id", None)
            if not native:
                return PermissionResultDeny(message="Native request identity unavailable")
            if name == "AskUserQuestion":
                questions = claude_questions(inputs)
                if questions is None:
                    return PermissionResultDeny(message="Unsupported question")
                value, receipt = await execution.ask(native, "input", {"questions": questions})
                value = execution.reply_value(native, value, receipt)
                if value:
                    return PermissionResultAllow(updated_input=claude_answers(inputs, questions, value))
                return PermissionResultDeny(message="User did not answer")
            if name not in ("Write", "Edit"):
                return PermissionResultDeny(message="Managed tool unavailable")
            can_approve = inside(job["path"], inputs.get("file_path"))
            value, receipt = await execution.ask(native, "permission", {"type": name, "parameters": inputs,
                "reason": getattr(context, "decision_reason", None), "title": getattr(context, "title", None),
                "blockedPath": getattr(context, "blocked_path", None), "canApprove": can_approve})
            value = execution.reply_value(native, value, receipt)
            if value is True:
                return PermissionResultAllow(updated_input=inputs)
            return PermissionResultDeny(message="User denied or request expired")

        args = {"strict-mcp-config": None}
        if not job["native"]:
            args["session-id"] = session_id
        options = ClaudeAgentOptions(cwd=job["path"], resume=job["native"], extra_args=args,
            permission_mode="default", can_use_tool=permission, setting_sources=[],
            include_partial_messages=True,
            hooks={"PreToolUse": [HookMatcher(hooks=[confine_tool])]},
            tools=["Read", "Grep", "Glob", "Write", "Edit", "AskUserQuestion"], mcp_servers={}, plugins=[],
            disallowed_tools=["Bash", "WebFetch", "WebSearch", "Agent", "mcp__*", *self.denied], max_turns=24)
        async with ClaudeSDKClient(options) as client:
            execution.handle = client
            execution.authorize()
            await client.query(execution.input_prompt(), session_id=session_id)
            async for message in client.receive_response():
                if isinstance(message, SystemMessage) and message.subtype == "init":
                    if message.data["session_id"] != session_id:
                        raise ProtocolFailure()
                    execution.started(session_id, None)
                elif isinstance(message, StreamEvent) and message.session_id == session_id:
                    event = message.event
                    delta = event.get("delta") or {}
                    if event.get("type") == "content_block_delta" and delta.get("type") == "text_delta":
                        draft = text_prefix(draft + delta.get("text", ""))
                        execution.activity(text_prefix("\n".join([*results, draft])))
                elif isinstance(message, AssistantMessage):
                    for block in message.content:
                        if isinstance(block, TextBlock) and len(results) < 16:
                            results.append(text_prefix(block.text))
                            draft = ""
                            execution.activity(text_prefix("\n".join(results)))
                        elif isinstance(block, ToolUseBlock):
                            if len(tools) < 64:
                                tools[block.id] = block.name
                                execution.tool(block.id, block.name, False)
                elif isinstance(message, UserMessage) and isinstance(message.content, list):
                    for block in message.content:
                        if isinstance(block, ToolResultBlock):
                            execution.end_request(block.tool_use_id, True)
                            if name := tools.pop(block.tool_use_id, None):
                                execution.tool(block.tool_use_id, name, True)
                elif isinstance(message, ResultMessage):
                    if message.session_id != session_id:
                        raise ProtocolFailure()
                    usage = message.usage or {}
                    with execution.store.tx(False) as db:
                        state = db.execute("SELECT state FROM managed_jobs WHERE id=?", (job["id"],)).fetchone()[0]
                    terminal = ("succeeded" if not message.is_error else
                        "unknown" if state == "interrupting" else "failed")
                    return terminal, text_prefix(message.result or "\n".join(results)) or None, provider_tokens(usage, (
                        "input_tokens", "output_tokens", "cache_creation_input_tokens", "cache_read_input_tokens"))
            raise ProtocolFailure()
