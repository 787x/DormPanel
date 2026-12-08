"""HTTPS API and pull-based WebSocket publication with per-socket backpressure."""
import asyncio
from contextlib import asynccontextmanager
import ipaddress
import logging
import sqlite3
import time
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from fastapi import FastAPI, HTTPException, Query, Request, WebSocket
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from .adapters import scan_all
from .protocol import MAX_INPUT, STATES, TERMINAL, VERSION, clock, decode, identifier, integer, stable
from .store import BudgetError, digest, statistics, statistics_range

LOG = logging.getLogger("dormpanel.agent")
DAY = 86_400_000
CONTROLS = {key: False for key in ("submit", "cancel", "continue", "remoteApproval")}


def token(headers):
    value = headers.get("authorization", "")
    return value[7:] if value.startswith("Bearer ") else ""


async def body(request):
    if request.headers.get("content-type", "").split(";")[0].strip() != "application/json":
        raise HTTPException(415)
    parts = bytearray()
    try:
        async with asyncio.timeout(3):
            async for chunk in request.stream():
                if len(chunk) + len(parts) > MAX_INPUT:
                    raise HTTPException(413)
                parts.extend(chunk)
        return decode(parts)
    except TimeoutError as exc:
        raise HTTPException(408) from exc
    except (ValueError, RecursionError, UnicodeError) as exc:
        raise HTTPException(400, "invalid JSON") from exc


def create_app(store, adapters=(), days=30, demo=False, scan_interval=3):
    loop = None
    changed = asyncio.Condition()
    revision = 0
    sockets = 0

    async def changed_now():
        nonlocal revision
        async with changed:
            revision += 1
            changed.notify_all()

    def wake():
        if loop is not None:
            loop.call_soon_threadsafe(lambda: asyncio.create_task(changed_now()))

    async def wait_after(previous):
        async with changed:
            await changed.wait_for(lambda: revision != previous)

    async def collect():
        from .demo import advance
        tick = 0
        while True:
            try:
                await asyncio.to_thread(scan_all, adapters, store, wake)
                if demo:
                    await asyncio.to_thread(advance, store, tick)
                    wake()
                if tick % 20 == 0:
                    await asyncio.to_thread(store.prune, days)
                    wake()
            except (sqlite3.Error, BudgetError, ValueError, OSError):
                LOG.warning("collector or maintenance paused due to storage or resource limits")
            tick += 1
            await asyncio.sleep(scan_interval)

    @asynccontextmanager
    async def lifespan(_):
        nonlocal loop
        loop = asyncio.get_running_loop()
        await asyncio.to_thread(store.restart)
        if demo:
            for provider in ("codex", "claude", "antigravity", "custom"):
                await asyncio.to_thread(store.status, provider, "DEMO",
                                        ["state", "tools", "plan", "tokens", "waitInput", "permissionObservation"])
        else:
            await asyncio.to_thread(store.status, "custom", "AVAILABLE",
                                    ["state", "tools", "plan", "tokens", "waitInput", "permissionObservation"])
        worker = asyncio.create_task(collect())
        try:
            yield
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)
            loop = None

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.middleware("http")
    async def protect(request, call_next):
        if request.headers.get("origin") or request.url.scheme != "https" or request.url.query and len(request.url.query) > 1024:
            return JSONResponse({"detail": "request rejected"}, status_code=403)
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_, __):
        return JSONResponse({"detail": "invalid request"}, status_code=422)

    @app.exception_handler(BudgetError)
    @app.exception_handler(sqlite3.Error)
    async def budget(_, __):
        LOG.warning("API storage operation unavailable")
        return JSONResponse({"detail": "storage or resource budget unavailable"}, status_code=503)

    async def observe(request):
        client = await asyncio.to_thread(store.auth, token(request.headers))
        if not client:
            raise HTTPException(401)
        return client[0]

    @app.get("/v1/health")
    def health():
        with store.tx(False) as db:
            return {"version": VERSION, "healthy": db.execute("SELECT 1").fetchone()[0] == 1}

    @app.get("/v1/capabilities")
    async def capabilities(request: Request):
        client = await observe(request)
        snapshot = await asyncio.to_thread(store.snapshot, client)
        return {"version": VERSION, "supportedVersions": [VERSION], "hostId": store.host,
                "providers": snapshot["providers"], "features": {"history": True, "alerts": True}, "controls": CONTROLS}

    @app.post("/v1/pair")
    async def pair(request: Request):
        data = await body(request)
        if set(data) != {"code", "label"} or not isinstance(data["code"], str):
            raise HTTPException(400, "invalid pairing request")
        try:
            label = identifier(data["label"])
        except ValueError as exc:
            raise HTTPException(400, "invalid device label") from exc
        result = await asyncio.to_thread(store.pair, data["code"], label)
        if result is None:
            raise HTTPException(403, "pairing unavailable")
        return result

    @app.get("/v1/snapshot")
    async def snapshot(request: Request):
        return await asyncio.to_thread(store.snapshot, await observe(request))

    @app.post("/v1/events")
    async def ingest(request: Request):
        try:
            local = request.client and ipaddress.ip_address(request.client.host).is_loopback
        except ValueError:
            local = False
        if not local:
            raise HTTPException(403)
        secret = token(request.headers)
        publisher = await asyncio.to_thread(store.auth, secret, True)
        if publisher is None:
            raise HTTPException(401)
        raw = await body(request)

        def commit():
            with store.tx() as db:
                source = publisher[0]
                if not db.execute("SELECT 1 FROM publishers WHERE id=? AND token=?",
                                  (source, digest(secret))).fetchone():
                    raise HTTPException(401)
                if source == "claude-hook":
                    if raw.get("type") not in {"session.started", "session.ended", "task.completed", "task.failed",
                                              "tool.started", "tool.completed", "approval.requested", "approval.resolved", "task.updated"}:
                        raise ValueError("invalid hook event")
                    return store.ingest(db, raw, "claude", "claude", confidence="observed")
                return store.ingest(db, raw, "custom", source)

        try:
            seq = await asyncio.to_thread(commit)
        except (ValueError, KeyError, TypeError) as exc:
            raise HTTPException(400, "invalid event") from exc
        await changed_now()
        return {"applied": seq is not None, "seq": seq}

    @app.get("/v1/tasks")
    async def tasks(request: Request, host: str | None = None, provider: str | None = None,
                    project: str | None = None, state: str | None = None, start: int | None = None,
                    end: int | None = None, before: str | None = None, limit: int = Query(25, ge=1, le=50)):
        await observe(request)
        try:
            for field in (host, provider, project):
                if field is not None:
                    identifier(field)
            if state is not None and state not in STATES:
                raise ValueError()
            end = clock() + 1 if end is None else integer(end, 1)
            start = max(0, end - days * DAY) if start is None else integer(start)
            if not 0 < end - start <= 366 * DAY:
                raise ValueError()
            if before is not None:
                stamp, key = before.split(":", 1)
                before = (integer(int(stamp)), identifier(key))
        except ValueError as exc:
            raise HTTPException(400, "invalid filters") from exc
        items = [] if host and host != store.host else await asyncio.to_thread(
            store.page, {"provider": provider, "project": project, "state": state, "start": start, "end": end},
            limit, before)
        cursor = f"{items[limit - 1]['startedAt']}:{items[limit - 1]['taskId']}" if len(items) > limit else None
        return {"items": items[:limit], "next": cursor}

    @app.get("/v1/tasks/{task_id}")
    async def task(request: Request, task_id: str):
        await observe(request)

        def load():
            import json
            with store.tx(False) as db:
                row = db.execute("SELECT body FROM tasks WHERE id=?", (task_id,)).fetchone()
                return store.visible_task(json.loads(row[0]), store.meta(db, "boot")) if row else None

        result = await asyncio.to_thread(load)
        if result is None:
            raise HTTPException(404)
        return result

    @app.get("/v1/statistics")
    async def stats(request: Request, period: str = "today", zone: str = "UTC",
                    start: int | None = None, end: int | None = None):
        await observe(request)
        try:
            if period not in ("today", "week", "month", "range") or len(zone) > 64:
                raise ValueError()
            if period != "range":
                start, end = statistics_range(period, zone)
            else:
                ZoneInfo(zone)
            if not 0 < integer(end) - integer(start) <= 366 * DAY:
                raise ValueError()
        except (ValueError, ZoneInfoNotFoundError) as exc:
            raise HTTPException(400, "invalid statistics range") from exc

        def load():
            with store.tx(False) as db:
                return dict(statistics(db, start, end), zone=zone, period=period)

        return await asyncio.to_thread(load)

    @app.get("/v1/alerts")
    async def alerts(request: Request):
        client = await observe(request)

        def load():
            with store.tx(False) as db:
                return store.alerts(db, client)

        return {"items": await asyncio.to_thread(load)}

    @app.post("/v1/alerts/{alert_id}/ack")
    async def ack(request: Request, alert_id: str):
        client = await observe(request)
        if not await asyncio.to_thread(store.acknowledge, client, alert_id):
            raise HTTPException(403)
        await changed_now()
        return {"acknowledged": True}

    @app.websocket("/v1/events")
    async def subscribe(ws: WebSocket):
        nonlocal sockets
        if ws.headers.get("origin") or ws.url.scheme != "wss":
            await ws.close()
            return
        if sockets >= 16:
            await ws.close()
            return
        sockets += 1
        connected = False
        receive = None
        try:
            client = await asyncio.wait_for(asyncio.to_thread(store.auth, token(ws.headers)), 4)
            if client is None:
                await ws.close()
                return
            await ws.accept()
            connected = True
            values = ws.query_params
            try:
                epoch = identifier(values.get("epoch"))
                cursor = integer(int(values.get("cursor", "-1")))
            except ValueError:
                await ws.close(1008)
                return
            receive = asyncio.create_task(ws.receive())

            initial_head = None
            heartbeat_at = 0
            while not receive.done():
                previous_revision = revision
                state, head, frames = await asyncio.to_thread(store.batch, epoch, cursor, client[0])
                if state == "revoked":
                    await ws.close(4401)
                    return
                if state == "reset":
                    await asyncio.wait_for(ws.send_json({"type": "reset", "version": VERSION}), 3)
                    await ws.close(4409)
                    return
                if initial_head is None:
                    initial_head = head
                if frames:
                    for frame in frames:
                        if receive.done():
                            return
                        if not await asyncio.to_thread(store.auth, token(ws.headers)):
                            await ws.close(4401)
                            return
                        frame["delivery"] = "replay" if frame["seq"] <= initial_head else "live"
                        await asyncio.wait_for(ws.send_json(frame), 3)
                        cursor = frame["seq"]
                else:
                    if time.monotonic() >= heartbeat_at:
                        await asyncio.wait_for(ws.send_json({"type": "ready", "version": VERSION, "epoch": epoch,
                                                            "hostId": store.host, "cursor": head}), 3)
                        heartbeat_at = time.monotonic() + 20
                    waiter = asyncio.create_task(wait_after(previous_revision))
                    try:
                        await asyncio.wait({receive, waiter}, timeout=3, return_when=asyncio.FIRST_COMPLETED)
                    finally:
                        waiter.cancel()
            if receive.result()["type"] != "websocket.disconnect":
                await ws.close(1008)
        except (TimeoutError, OSError, RuntimeError, sqlite3.Error):
            if connected:
                try:
                    await asyncio.wait_for(ws.close(1013), 1)
                except (TimeoutError, RuntimeError, OSError):
                    pass
        finally:
            if receive is not None:
                receive.cancel()
            sockets -= 1

    return app
