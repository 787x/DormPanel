"""Read-only Agent Bridge integration."""

import asyncio
from hashlib import sha256
import json
import re
import ssl
from urllib.parse import urlsplit

from aiohttp import ClientError, ClientSession, ClientTimeout, TraceConfig, WSMsgType
from homeassistant.helpers.storage import Store

IDENTITY = re.compile(r"[A-Za-z0-9_.:-]{1,128}\Z")
TOKEN = re.compile(r"[A-Za-z0-9_-]{43,128}\Z")
LIMIT = 2 * 1024 * 1024
EVENT = "dormpanel_agent_alert"
KINDS = {"PERMISSION", "INPUT", "COMPLETED", "FAILED"}


def source_path(config):
    path = urlsplit(config["url"]).path
    if config.get("hubVersion") == 1:
        return path == "/hub/v1/" + config["hostId"]
    return path in ("", "/")


def tls_context(config):
    """Build a trust store with the explicitly accepted public certificate."""
    address = urlsplit(config["url"])
    if (address.scheme != "https" or not address.hostname or address.username or
            address.password or not source_path(config) or address.fragment or address.query):
        raise ValueError("An HTTPS Bridge origin is required")
    pem = config["certificate"]
    if len(pem) > 8192 or pem.count("-----BEGIN CERTIFICATE-----") != 1:
        raise ValueError("One public certificate is required")
    if sha256(ssl.PEM_cert_to_DER_cert(pem.strip())).hexdigest() != config["sha256"]:
        raise ValueError("Certificate fingerprint mismatch")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cadata=pem)
    return context


async def refuse_redirect(_session, _context, _params):
    raise ValueError("Bridge redirects are unsupported")


async def read_json(session, url, **options):
    async with session.request(options.pop("method", "GET"), url, allow_redirects=False, **options) as response:
        if response.status != 200:
            raise ValueError("Bridge request failed")
        data = bytearray()
        async for part in response.content.iter_chunked(16_384):
            data.extend(part)
            if len(data) > LIMIT:
                raise ValueError("Bridge response exceeds budget")
        result = json.loads(data)
        if not isinstance(result, dict):
            raise ValueError("Bridge response must be an object")
        return result


async def pair(hass, config):
    """Pair using the Bridge's observe-only scope."""
    if config.get("version") != 1 or not IDENTITY.fullmatch(config["hostId"]):
        raise ValueError("Unsupported source")
    if not re.fullmatch(r"[A-Za-z0-9_-]{24}", config["code"]):
        raise ValueError("Invalid pairing code")
    tls = await hass.async_add_executor_job(tls_context, config)
    origin = config["url"].rstrip("/")
    async with ClientSession(timeout=ClientTimeout(total=8)) as session:
        health = await read_json(session, origin + "/v1/health", ssl=tls)
        if (health.get("version") != 1 or health.get("hostId") != config["hostId"] or
                health.get("hubVersion") != config.get("hubVersion")):
            raise ValueError("Bridge source identity mismatch")
        result = await read_json(session, origin + "/v1/pair", ssl=tls, method="POST",
                                 json={"code": config["code"], "label": "Home-Assistant"})
        if (result.get("hostId") != config["hostId"] or result.get("version") != 1 or
                result.get("scopes") != ["observe"] or not TOKEN.fullmatch(result["token"])):
            raise ValueError("Bridge pairing requires an observe-only code")
    return {key: config[key] for key in ("url", "certificate", "sha256", "hostId", "hubVersion") if key in config} | {
        "token": result["token"],
    }


def metrics(snapshot, statistics):
    tasks = [task for task in snapshot.get("tasks", []) if task.get("observation") == "ACTIVE"]
    requests = [request for task in tasks for request in task.get("requests", [])]
    return {
        "active": len(tasks),
        # The Bridge administrator explicitly opts in to the aggregate observation.
        "queued": snapshot.get("hostQueued"),
        "approval": sum(row.get("kind") == "PERMISSION" for row in requests),
        "input": sum(row.get("kind") == "INPUT" for row in requests),
        "ended": statistics.get("endedInRange"),
        "failed": statistics.get("failedInRange"),
        "tokens": statistics.get("tokens"),
        "needs_attention": bool(requests) or any(task.get("wait") for task in tasks),
        "partial": bool(snapshot.get("alertsOverflow") or snapshot.get("alertCoverageGaps") or
                        any(task.get("requestsOverflow") or task.get("observation") == "STALE"
                            for task in snapshot.get("tasks", [])) or
                        statistics.get("partialTokenSamples") or statistics.get("tokenSamples", 0) < statistics.get("executions", 0)),
        "providers": ", ".join(
            row["id"] + ": " + row["state"] for row in snapshot.get("providers", [])
            if IDENTITY.fullmatch(row.get("id", "")) and IDENTITY.fullmatch(row.get("state", ""))
        )[:250] or None,
    }


class AgentSource:
    """One stream per configured host. A restart starts with a fresh boundary."""

    def __init__(self, hass, config):
        self.hass = hass
        self.config = config
        self.host = config["hostId"]
        self.store = Store(hass, 1, f"dormpanel.agent.{sha256(self.host.encode()).hexdigest()}")
        self.listeners = set()
        self.task = None
        self.values = {}
        self.connected = False
        self.seen = {}

    def notify(self, connected, values=None):
        if self.connected == connected and self.values == values:
            return
        self.connected = connected
        self.values = values or {}
        for callback in self.listeners:
            callback()

    def start(self, entry):
        self.task = entry.async_create_background_task(self.hass, self.run(), "DormPanel Agent observation")

    async def stop(self):
        if self.task:
            self.task.cancel()
            await asyncio.gather(self.task, return_exceptions=True)
            self.task = None

    async def run(self):
        delay = 2
        while True:
            try:
                if not self.seen:
                    available = (await self.store.async_load()) or {}
                    if not isinstance(available, dict):
                        raise ValueError("AI alert evidence is invalid")
                    self.seen = available
                await self.stream()
                delay = 2
            except (ClientError, TimeoutError, OSError, ValueError, TypeError, KeyError):
                if self.connected:
                    delay = 2
            finally:
                self.notify(False)
            await asyncio.sleep(delay)
            delay = min(90, delay * 2)

    async def stream(self):
        tls = await self.hass.async_add_executor_job(tls_context, self.config)
        origin = self.config["url"].rstrip("/")
        headers = {"Authorization": "Bearer " + self.config["token"]}
        trace = TraceConfig()
        trace.on_request_redirect.append(refuse_redirect)
        async with ClientSession(headers=headers, timeout=ClientTimeout(total=8), trace_configs=[trace]) as session:
            async def snapshot():
                state = await read_json(session, origin + "/v1/snapshot", ssl=tls)
                if state.get("version") != 1 or state.get("hostId") != self.host:
                    raise ValueError("Unexpected Bridge identity")
                return state

            state = await snapshot()
            epoch, cursor = state["epoch"], state["cursor"]
            # Check the REST origin before authorizing the WSS handshake.
            # The configured certificate is the only trust anchor for both.
            stream_url = origin.replace("https:", "wss:", 1) + "/v1/events"
            async with session.ws_connect(stream_url, ssl=tls, max_msg_size=65_536,
                                          params={"epoch": epoch, "cursor": cursor}, heartbeat=20) as socket:
                ready = False
                while True:
                    frame = await socket.receive(timeout=45)
                    if frame.type != WSMsgType.TEXT:
                        return
                    data = frame.json()
                    if (not isinstance(data, dict) or data.get("version") != 1 or data.get("hostId") != self.host or
                            data.get("epoch") != epoch):
                        raise ValueError("Unexpected stream boundary")
                    if data.get("type") == "ready" and data.get("cursor") == cursor:
                        if not ready and data.get("initial") is not True:
                            raise ValueError("Missing initial boundary")
                        ready = True
                        state = await snapshot()
                        try:
                            stats = await read_json(session, origin + "/v1/statistics", ssl=tls,
                                                    params={"zone": self.hass.config.time_zone})
                        except (ClientError, TimeoutError, ValueError):
                            stats = {}
                        self.notify(True, metrics(state, stats.get("total", {})))
                        continue
                    if data.get("seq") != cursor + 1:
                        raise ValueError("Bridge stream gap")
                    cursor += 1
                    alert = data.get("alert")
                    if ready and data.get("delivery") == "live" and isinstance(alert, dict):
                        await self.publish(alert, await snapshot())

    async def publish(self, alert, state):
        kind = alert.get("kind")
        aid = alert.get("id", "")
        task_id = alert.get("taskId", "")
        provider = alert.get("provider", "")
        if (kind not in KINDS or not all(isinstance(value, str) and IDENTITY.fullmatch(value)
                                        for value in (aid, task_id, provider)) or aid in self.seen):
            return
        if not any(row.get("id") == aid and row.get("taskId") == task_id and row.get("kind") == kind
                   for row in state.get("alerts", [])):
            return
        if alert.get("requestId") and not any(
            task.get("taskId") == task_id and task.get("observation") == "ACTIVE" and
            any(request.get("requestId") == alert["requestId"] and request.get("kind") == kind
                for request in task.get("requests", [])) for task in state.get("tasks", [])
        ):
            return
        time = alert.get("time")
        age = state.get("referenceTime", 0) - time if isinstance(time, int) else -1
        if not 0 <= age < 300_000:
            return
        seen = dict(sorted(self.seen.items(), key=lambda item: item[1])[-1023:])
        seen[aid] = time
        await self.store.async_save(seen)
        self.seen = seen
        self.hass.bus.async_fire(EVENT, {
            "host_id": self.host, "provider": provider, "task_id": task_id,
            "event_id": aid, "kind": kind, "time": time,
        })
