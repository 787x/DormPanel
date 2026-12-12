"""Isolated real TLS Bridge with a deterministic managed Provider."""

import argparse
import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory

import uvicorn
from fastapi.responses import JSONResponse

from dormpanel_agent.cli import certificates
from dormpanel_agent.managed import Managed, set_grants
from dormpanel_agent.protocol import clock
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


class FixtureProvider:
    async def run(self, execution):
        execution.started("fixture-" + execution.job["id"], None)
        if execution.job["title"] == "Browser first":
            await execution.ask("browser-fixture", "permission",
                {"type": "commandExecution", "canApprove": True, "command": "Fixture private permission"}, ttl=90_000)
        return "succeeded", "Hub integration fixture", 12


async def serve(root, host, port):
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not (root / "tls.pem").exists():
        certificates(root, host)
    repo = root / "repo"
    repo.mkdir(exist_ok=True)
    store = Store(root / "agent.sqlite")
    managed = Managed(store, {"projects": {"fixture": {"root": str(repo), "useExisting": True,
                      "providers": ["codex"]}}}, {"codex": FixtureProvider()})
    app = create_app(store, managed=managed)
    hidden = set()

    @app.middleware("http")
    async def lose_test_response(request, call_next):
        if request.method == "POST" and request.url.path == "/v1/control/commands":
            command = await request.json()
            result = await call_next(request)
            title = command.get("title")
            if title == "Late authorization fixture" and result.status_code == 200:
                (root / "late-receipt-ready").touch()
                for _ in range(100):
                    if (root / "late-receipt-release").exists():
                        break
                    await asyncio.sleep(0.05)
            if title in ("Lost response fixture", "Recovery at response") and title not in hidden and result.status_code == 200:
                hidden.add(title)
                return JSONResponse({"detail": "fixture_hid_committed_response"}, status_code=503)
            return result
        return await call_next(request)

    server = uvicorn.Server(uvicorn.Config(app, host=host, port=port, ssl_certfile=str(root / "tls.pem"),
        ssl_keyfile=str(root / "tls.key"), access_log=False, proxy_headers=False))
    await server.serve()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("host")
    parser.add_argument("port", type=int)
    parser.add_argument("--issue", action="store_true")
    parser.add_argument("--grant")
    parser.add_argument("--revoke")
    parser.add_argument("--rotate-cert", action="store_true")
    parser.add_argument("--emit", choices=["start", "wait", "finish"])
    args = parser.parse_args()
    if args.issue:
        print(Store(args.root / "agent.sqlite").open_pairing())
    elif args.rotate_cert:
        with TemporaryDirectory(dir=args.root) as temp:
            directory = Path(temp)
            certificates(directory, args.host)
            for name in ("tls.key", "tls.pem"):
                (directory / name).replace(args.root / name)
    elif args.emit:
        store = Store(args.root / "agent.sqlite")
        order, kind, data = {
            "start": (1, "task.started", {"taskTitle": "Browser live fixture"}),
            "wait": (2, "approval.requested", {"callId": "live-call"}),
            "finish": (3, "task.completed", {}),
        }[args.emit]
        with store.tx() as db:
            store.ingest(db, {"version": 1, "id": "browser-live-" + str(order), "sessionId": "browser",
                "turnId": "live", "type": kind, "time": clock(), "order": order, "data": data}, "custom", "browser")
    elif args.grant or args.revoke:
        store = Store(args.root / "agent.sqlite")
        with store.tx(False) as db:
            target = args.grant or args.revoke
            client = db.execute("SELECT id FROM clients WHERE id=? OR label=? ORDER BY rowid DESC", (target, target)).fetchone()
        set_grants(store, client[0], "fixture", ["task_control", "approval", "session_content"] if args.grant else [])
    else:
        asyncio.run(serve(args.root, args.host, args.port))
