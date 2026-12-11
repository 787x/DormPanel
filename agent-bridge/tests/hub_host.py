"""Isolated real TLS Bridge with a deterministic managed Provider."""

import argparse
import asyncio
from pathlib import Path

import uvicorn
from fastapi.responses import JSONResponse

from dormpanel_agent.cli import certificates
from dormpanel_agent.managed import Managed, set_grants
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


class FixtureProvider:
    async def run(self, execution):
        execution.started("fixture-" + execution.job["id"], None)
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
    hidden = False

    @app.middleware("http")
    async def lose_test_response(request, call_next):
        nonlocal hidden
        if request.method == "POST" and request.url.path == "/v1/control/commands":
            command = await request.json()
            result = await call_next(request)
            if not hidden and command.get("title") == "Lost response fixture" and result.status_code == 200:
                hidden = True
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
    args = parser.parse_args()
    if args.issue:
        print(Store(args.root / "agent.sqlite").open_pairing())
    elif args.grant:
        store = Store(args.root / "agent.sqlite")
        with store.tx(False) as db:
            client = db.execute("SELECT id FROM clients WHERE label=?", (args.grant,)).fetchone()
        set_grants(store, client[0], "fixture", ["task_control", "approval", "session_content"])
    else:
        asyncio.run(serve(args.root, args.host, args.port))
