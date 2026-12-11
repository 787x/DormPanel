"""Opt-in X08E real Codex fixture. Use a new, empty directory and an existing login."""
import argparse
import asyncio
import json
from pathlib import Path
import subprocess

import uvicorn
from fastapi.responses import JSONResponse

from dormpanel_agent.cli import connectivity, init, private_write
from dormpanel_agent.managed import Managed, set_grants
from dormpanel_agent.managed_providers import load_providers
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


async def run(args):
    root = args.root.resolve()
    if root.exists():
        raise ValueError("fixture directory must be new")
    init(root, None, args.port, False)
    repo = root / "fixture"
    repo.mkdir()
    subprocess.run(["git", "init", "--quiet", str(repo)], check=True)
    store = Store(root / "agent.sqlite")
    options = {
        "providers": {"codex": {"executable": str(args.codex), "acceptExecutionBoundary": True,
                                "defaultModel": args.model, "commandApproval": True,
                                "approvalPolicy": "untrusted"}},
        "projects": {"fixture": {"root": str(repo), "providers": ["codex"], "useExisting": True}},
    }
    providers, _ = load_providers(options)
    if "codex" not in providers:
        raise ValueError("fixture requires the supported Codex binary")
    managed = Managed(store, options, providers)
    pair = connectivity(root, {"lan": None, "port": args.port}) | {
        "hostId": store.host, "code": store.open_pairing(), "version": 1}
    private_write(root / "pair.json", json.dumps(pair).encode())
    app = create_app(store, managed=managed)
    if args.drop_first_command:
        dropped = False

        @app.middleware("http")
        async def drop_first_command(request, call_next):
            nonlocal dropped
            response = await call_next(request)
            if request.method == "POST" and request.url.path == "/v1/control/commands" and response.status_code == 200 and not dropped:
                dropped = True
                return JSONResponse({"detail": "fixture concealed committed response"}, status_code=503)
            return response

    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=args.port,
        ssl_certfile=str(root / "tls.pem"), ssl_keyfile=str(root / "tls.key"), access_log=False, proxy_headers=False))

    async def authorize_fixture_device():
        while not server.should_exit:
            with store.tx(False) as db:
                device = db.execute("SELECT id FROM clients WHERE label='DormPanel-X08E'").fetchone()
            if device:
                set_grants(store, device[0], "fixture", ["task_control", "approval", "session_content"])
                return
            await asyncio.sleep(0.25)

    grant = asyncio.create_task(authorize_fixture_device())
    try:
        await server.serve()
    finally:
        grant.cancel()
        await asyncio.gather(grant, return_exceptions=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--codex", type=Path, required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--drop-first-command", action="store_true")
    asyncio.run(run(parser.parse_args()))
