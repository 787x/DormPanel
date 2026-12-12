"""Isolated real TLS Bridge with a deterministic managed Provider."""

import argparse
import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory

import uvicorn
from fastapi.responses import JSONResponse

from dormpanel_agent.cli import certificates
from dormpanel_agent.managed import Managed, archive_unknown, set_grants
from dormpanel_agent.protocol import clock
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


class FixtureProvider:
    capabilities = {"interrupt": True}

    def __init__(self, root):
        self.root = root

    async def interrupt(self):
        if self.root.name == "retry-admission":
            with (self.root / "provider-interrupts").open("a") as log:
                log.write("interrupt\n")

    async def run(self, execution):
        execution.started("fixture-" + execution.job["id"], None)
        title = execution.job["title"] or ""
        if title.startswith("Interrupt ") or title == "Parked pending":
            if title == "Interrupt retry admission":
                for _ in range(900):
                    if (self.root / "allow-interrupt").exists():
                        break
                    await asyncio.sleep(0.1)
            execution.handle = self
            if title == "Interrupt retry admission":
                (self.root / "interrupt-ready").touch()
            marker = self.root / ("release-" + execution.job["id"])
            for _ in range(900):
                if marker.exists():
                    outcome = "unknown" if title == "Interrupt unknown" else "cancelled" if title.startswith("Interrupt ") else "succeeded"
                    return outcome, "deterministic fixture outcome", 12
                await asyncio.sleep(0.1)
            return "unknown", "fixture release not received", None
        if title.startswith("Expiry fixture"):
            value, receipt = await execution.ask("expire-fixture", "permission",
                {"type": "commandExecution", "canApprove": True, "command": "Fixture expiry"}, ttl=90_000)
            if receipt:
                with execution.store.tx() as db:
                    db.execute("UPDATE managed_requests SET expires=? WHERE task=?", (clock() - 1, execution.job["id"]))
                execution.reply_value("expire-fixture", value, receipt)
                execution.end_request("expire-fixture", False)
        if title == "Browser first":
            await execution.ask("browser-fixture", "permission",
                {"type": "commandExecution", "canApprove": True, "command": "Fixture private permission"}, ttl=90_000)
        return "succeeded", "Hub integration fixture", 12


def project_names(root):
    if root.name == "lifecycle":
        return ("fixture", "fixture-observed", "fixture-expiry", "fixture-park")
    if root.name == "browser":
        return ("fixture", "fixture-expiry")
    return ("fixture",)


async def serve(root, host, port):
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not (root / "tls.pem").exists():
        certificates(root, host)
    projects = {}
    for project in project_names(root):
        repo = root / project
        repo.mkdir(exist_ok=True)
        projects[project] = {"root": str(repo), "useExisting": True, "providers": ["codex"]}
    store = Store(root / "agent.sqlite")
    managed = Managed(store, {"parallel":4, "providerParallel":{"codex":4}, "projects":projects},
                      {"codex": FixtureProvider(root)})
    app = create_app(store, managed=managed)
    hidden = set()

    @app.middleware("http")
    async def lose_test_response(request, call_next):
        if request.method == "POST" and request.url.path == "/v1/control/commands":
            command = await request.json()
            operation = command.get("operationId", "")
            if root.name == "retry-admission" and command.get("action") == "interrupt":
                with (root / "http-interrupts").open("a") as log:
                    log.write(operation + "\n")
                if (root / "hold-interrupt-response").exists():
                    (root / "retry-arrived").touch()
                    for _ in range(120):
                        if (root / "allow-retry-dispatch").exists():
                            break
                        await asyncio.sleep(0.05)
            result = await call_next(request)
            if root.name == "retry-admission" and command.get("action") == "interrupt" and result.status_code == 200:
                if (root / "hold-interrupt-response").exists():
                    (root / "retry-admitted").touch()
                    for _ in range(120):
                        if (root / "lose-retry-response").exists():
                            break
                        await asyncio.sleep(0.05)
                    return JSONResponse({"detail": "fixture_hid_committed_response"}, status_code=503)
            title = command.get("title")
            if title == "Late authorization fixture" and result.status_code == 200:
                (root / "late-receipt-ready").touch()
                for _ in range(100):
                    if (root / "late-receipt-release").exists():
                        break
                    await asyncio.sleep(0.05)
            if title in ("Lost response fixture", "Recovery at response", "Parked pending") and title not in hidden and result.status_code == 200:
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
    parser.add_argument("--revoke-client")
    parser.add_argument("--close-unknown", nargs=2)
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
    elif args.close_unknown:
        store = Store(args.root / "agent.sqlite")
        client, operation = args.close_unknown
        # Simulate separately verified isolation release before the actual admin archive path.
        with store.tx() as db:
            db.execute("UPDATE managed_jobs SET released=1 WHERE id=(SELECT target FROM managed_receipts WHERE owner=? AND id=?)",
                       (client, operation))
        archive_unknown(store, client, operation)
    elif args.revoke_client:
        with Store(args.root / "agent.sqlite").tx() as db:
            db.execute("DELETE FROM clients WHERE id=?", (args.revoke_client,))
    elif args.grant or args.revoke:
        store = Store(args.root / "agent.sqlite")
        with store.tx(False) as db:
            target = args.grant or args.revoke
            client = db.execute("SELECT id FROM clients WHERE id=? OR label=? ORDER BY rowid DESC", (target, target)).fetchone()
        for project in project_names(args.root):
            set_grants(store, client[0], project, ["task_control", "approval", "session_content"] if args.grant else [])
    else:
        asyncio.run(serve(args.root, args.host, args.port))
