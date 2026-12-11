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
from .demo import CAPABILITIES, advance
from .protocol import MAX_INPUT, STATES, VERSION, clock, decode, display_text, identifier, integer
from .git_projects import GitProjects, GitUnavailable
from .managed import ControlError
from .store import BudgetError, digest, statistics, statistics_range

LOG = logging.getLogger("dormpanel.agent")
DAY = 86_400_000
CONTROLS = {key: False for key in ("submit", "cancel", "continue", "remoteApproval")}


def token(headers):
    value = headers.get("authorization", "")
    return value[7:] if value.startswith("Bearer ") else ""


async def body(request, *, control=False):
    if request.headers.get("content-type", "").split(";")[0].strip() != "application/json":
        raise HTTPException(415)
    parts = bytearray()
    try:
        async with asyncio.timeout(3):
            async for chunk in request.stream():
                if len(chunk) + len(parts) > MAX_INPUT:
                    raise HTTPException(413)
                parts.extend(chunk)
        if control:
            import json

            def unique(pairs):
                value = dict(pairs)
                if len(value) != len(pairs):
                    raise ValueError("duplicate field")
                return value

            parsed = json.loads(parts.decode("utf-8"), object_pairs_hook=unique)
            if not isinstance(parsed, dict):
                raise ValueError("invalid command body")
            return parsed
        return decode(parts)
    except TimeoutError as exc:
        raise HTTPException(408) from exc
    except (ValueError, RecursionError, UnicodeError) as exc:
        raise HTTPException(400, "invalid JSON") from exc


def create_app(store, adapters=(), days=30, demo=False, scan_interval=3, *, host_label=None, public_labels=False,
               git_projects=None, managed=None, public_queue_count=False):
    store.public_labels = public_labels or demo
    store.managed_enabled = managed is not None
    store.public_queue_count = managed is not None and public_queue_count is True
    host_label = (display_text(host_label, 64) or "DormPanel Agent") if store.public_labels else None
    projects = GitProjects(git_projects if git_projects is not None else {}, store.host, store.public_labels)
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
        active_loop = loop
        if active_loop is not None and not active_loop.is_closed():
            active_loop.call_soon_threadsafe(lambda: asyncio.create_task(changed_now()))

    if managed:
        managed.wake = wake

    async def wait_after(previous):
        async with changed:
            await changed.wait_for(lambda: revision != previous)

    async def collect():
        tick = 0
        while True:
            try:
                scanning = asyncio.create_task(asyncio.to_thread(scan_all, adapters, store, wake))
                try:
                    await asyncio.shield(scanning)
                except asyncio.CancelledError:
                    await asyncio.gather(scanning, return_exceptions=True)
                    raise
                if demo:
                    await asyncio.to_thread(advance, store, tick)
                    wake()
                if tick % 20 == 0:
                    await asyncio.to_thread(store.prune, days)
                    wake()
                elif tick % 4 == 0:
                    await asyncio.to_thread(store.sweep_activity)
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
                await asyncio.to_thread(store.status, provider, "DEMO", CAPABILITIES)
        else:
            await asyncio.to_thread(store.status, "custom", "AVAILABLE",
                                    ["state", "tools", "plan", "tokens", "waitInput", "permissionObservation"])
        if managed:
            managed.recover()
            for provider in managed.providers.values():
                if hasattr(provider, "discover"):
                    try:
                        await provider.discover(store.path.parent)
                    except Exception:
                        LOG.warning("managed model discovery unavailable")
        worker = asyncio.create_task(collect())
        scheduler = asyncio.create_task(managed.run()) if managed else None
        recovery = None
        if managed:
            from .managed_git import reconcile
            recovery = asyncio.create_task(asyncio.to_thread(reconcile, managed))
        try:
            yield
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)
            if scheduler:
                scheduler.cancel()
                await asyncio.gather(scheduler, return_exceptions=True)
            if recovery:
                recovery.cancel()
                await asyncio.gather(recovery, return_exceptions=True)
            for adapter in adapters:
                adapter.close()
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
            return {"version": VERSION, "hostId": store.host, "healthy": db.execute("SELECT 1").fetchone()[0] == 1}

    @app.get("/v1/capabilities")
    async def capabilities(request: Request):
        client = await observe(request)
        snapshot = await asyncio.to_thread(store.snapshot, client)
        return {"version": VERSION, "supportedVersions": [VERSION], "hostId": store.host, "hostLabel": host_label,
                "providers": snapshot["providers"], "features": {"history": True, "alerts": True, "fixedInitialBoundary": True, "activityProjection": True, "projectGit": bool(projects.roots), "managedControl": managed is not None}, "controls": CONTROLS}

    @app.exception_handler(ControlError)
    async def control_error(_, error):
        result = {"detail": error.reason}
        if error.not_admitted:
            result.update(operationId=error.not_admitted, admission="notAccepted")
        return JSONResponse(result, status_code=error.status)

    if managed is not None:
        @app.get("/v1/control/tasks")
        async def control_page(request: Request, group: str | None = None, project: str | None = None,
                               provider: str | None = None, state: str | None = None, before: str | None = None,
                               limit: int = Query(32, ge=1, le=64)):
            return managed.page(await observe(request), group, project, provider, state, before, limit)

        @app.get("/v1/control")
        async def control(request: Request):
            return managed.snapshot(await observe(request))

        @app.get("/v1/control/tasks/{task_id}")
        async def control_task(request: Request, task_id: str):
            return managed.task(await observe(request), task_id)

        @app.get("/v1/control/observations/{task_id}")
        async def control_observation(request: Request, task_id: str):
            return managed.task(await observe(request), task_id, observation=True)

        @app.get("/v1/control/receipts/{operation}")
        async def control_receipt(request: Request, operation: str):
            return managed.receipt(await observe(request), operation)

        @app.get("/v1/control/receipts")
        async def control_receipts(request: Request, before: str | None = None, limit: int = Query(64, ge=1, le=64)):
            return managed.receipts(await observe(request), before, limit)

        @app.post("/v1/control/commands")
        async def control_command(request: Request):
            client = await observe(request)
            return await managed.command(client, await body(request, control=True))

        @app.get("/v1/control/audit")
        async def control_audit(request: Request):
            return managed.audit_page(await observe(request))

        @app.get("/v1/control/workspaces/{workspace}")
        async def control_workspace(request: Request, workspace: str, diff: bool = False):
            from .managed_git import inspect
            return await asyncio.to_thread(inspect, managed, await observe(request), workspace, diff)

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
        return dict(await asyncio.to_thread(store.snapshot, await observe(request)), hostLabel=host_label)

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
                    return store.claude_hook(db, raw, public_labels)
                return store.ingest(db, raw, "custom", source, display=public_labels)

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
                return store.visible_task(json.loads(row[0]), store.recent_at(db, task_id)) if row else None

        result = await asyncio.to_thread(load)
        if result is None:
            raise HTTPException(404)
        return result

    @app.get("/v1/projects/{project_id}/git")
    async def project_git(request: Request, project_id: str):
        await observe(request)
        if request.query_params:
            raise HTTPException(400, "project Git accepts only a project identity")
        try:
            project = identifier(project_id)
            result = await asyncio.to_thread(projects.query, project)
        except ValueError as exc:
            raise HTTPException(400, "invalid project identity") from exc
        except GitUnavailable as exc:
            raise HTTPException(503, "Git information unavailable") from exc
        if result is None:
            raise HTTPException(404, "project Git is not configured")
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
            synchronized = False
            heartbeat_at = 0

            async def send_ready(initial):
                frame = {"type": "ready", "version": VERSION, "epoch": epoch, "hostId": store.host,
                         "cursor": cursor, "initial": initial, "referenceTime": clock()}
                if managed and initial:
                    queued = await asyncio.to_thread(managed.count_at, client[0], epoch, cursor)
                    if queued is not None:
                        frame["managedQueued"] = queued
                await asyncio.wait_for(ws.send_json(frame), 3)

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
                if not synchronized and cursor == initial_head:
                    await send_ready(True)
                    synchronized = True
                    heartbeat_at = time.monotonic() + 20
                for frame in frames:
                    if receive.done():
                        return
                    if not await asyncio.to_thread(store.auth, token(ws.headers)):
                        await ws.close(4401)
                        return
                    frame["delivery"] = "live" if synchronized else "replay"
                    frame["referenceTime"] = clock()
                    await asyncio.wait_for(ws.send_json(frame), 3)
                    cursor = frame["seq"]
                    if not synchronized and cursor == initial_head:
                        await send_ready(True)
                        synchronized = True
                        heartbeat_at = time.monotonic() + 20
                if not frames:
                    if synchronized and time.monotonic() >= heartbeat_at:
                        await send_ready(False)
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
