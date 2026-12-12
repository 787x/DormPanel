"""Local administration. Management credentials never cross the network."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import sqlite3
import stat
import subprocess
import socket
import sys
import urllib.request
from uuid import uuid4

import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

from .adapters import ADAPTERS
from .protocol import MAX_INPUT, VERSION, decode, identifier
from .server import create_app
from .store import BudgetError, Store

DEFAULT = Path.home() / ".dormpanel-agent"


def private_write(path, data):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as file:
        file.write(data)


def lan_address(lan):
    value = ipaddress.ip_address(lan) if lan else None
    if value is not None and (not value.is_private or value.is_unspecified or value.is_loopback
                              or value.is_multicast or value.is_link_local):
        raise ValueError("LAN address must be a private unicast IP assigned to this host")
    return value


def certificates(root, lan):
    value = lan_address(lan)
    sans = [x509.DNSName("localhost"), x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]
    if value:
        sans.append(x509.IPAddress(value))
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "DormPanel Agent")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=5))
            .not_valid_after(now + timedelta(days=365)).add_extension(x509.SubjectAlternativeName(sans), False)
            .sign(key, hashes.SHA256()))
    private_write(root / "tls.key", key.private_bytes(serialization.Encoding.PEM,
                                                      serialization.PrivateFormat.PKCS8,
                                                      serialization.NoEncryption()))
    private_write(root / "tls.pem", cert.public_bytes(serialization.Encoding.PEM))



def tls_directory(root, config):
    slot = config.get("tlsSlot")
    if slot is None:
        return root
    if not isinstance(slot, str) or not re.fullmatch(r"[a-f0-9]{32}", slot):
        raise ValueError("invalid certificate slot")
    return root / slot


def init(root, lan, port, demo):
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    for name in ("config.json", "tls.key", "tls.pem", "agent.sqlite"):
        if (root / name).exists():
            raise ValueError("work directory already initialized or incomplete")
    certificates(root, lan)
    home = Path.home()
    codex = Path(os.environ.get("CODEX_HOME", home / ".codex"))
    config = {"lan": lan, "port": port, "demo": demo, "days": 30, "diskMiB": 128, "scanSeconds": 3,
              "adapters": {"codex": str(codex / "sessions"),
                           "claude": str(home / ".claude" / "projects"),
                           "antigravity": str(home / ".gemini" / "antigravity" / "brain")}}
    if demo:
        config["adapters"] = {}
    private_write(root / "config.json", json.dumps(config, indent=2).encode())


def connectivity(root, config, local=False):
    host = "127.0.0.1" if local or not config["lan"] else config["lan"]
    address = f"[{host}]" if ":" in host else host
    cert = x509.load_pem_x509_certificate((tls_directory(root, config) / "tls.pem").read_bytes())
    return {"url": f"https://{address}:{config['port']}", "sha256": cert.fingerprint(hashes.SHA256()).hex()}


@contextmanager
def server_lock(root):
    with (root / "serve.lock").open("a+b") as lock:
        lock.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def send(root, config, name, raw):
    import ssl
    context = ssl.create_default_context(cafile=str(tls_directory(root, config) / "tls.pem"))
    address = connectivity(root, config)["url"]
    secret = (root / f"{identifier(name)}.publisher").read_text().strip()
    request = urllib.request.Request(address + "/v1/events", raw, method="POST",
                                     headers={"Authorization": "Bearer " + secret,
                                              "Content-Type": "application/json"})
    # Avoid ambient HTTP(S) proxy settings for local credentials.
    if config["lan"]:
        request.full_url = connectivity(root, config, local=True)["url"] + "/v1/events"
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context))
    with opener.open(request, timeout=0.65) as response:
        return json.load(response)


def parser():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--home", type=Path, default=DEFAULT)
    cli.add_argument("--version", action="version", version=f"DormPanel Agent Bridge 0.1.0 / protocol {VERSION}")
    commands = cli.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("init")
    setup.add_argument("--lan")
    setup.add_argument("--port", type=int, default=8765, choices=range(1, 65536), metavar="PORT")
    setup.add_argument("--demo", action="store_true")
    renew = commands.add_parser("renew-tls")
    addresses = renew.add_mutually_exclusive_group()
    addresses.add_argument("--lan")
    addresses.add_argument("--local-only", action="store_true")
    for command in ("serve", "info", "doctor", "clients", "tls-public"):
        commands.add_parser(command)
    desktop = commands.add_parser("desktop")
    desktop.add_argument("--start-hidden", action="store_true")
    pair = commands.add_parser("pair")
    pair.add_argument("--ack", action="store_true")
    maintenance = commands.add_parser("maintain")
    maintenance.add_argument("--days", type=int)
    maintenance.add_argument("--compact", action="store_true")
    commands.add_parser("revoke").add_argument("client")
    commands.add_parser("publisher").add_argument("name")
    commands.add_parser("revoke-publisher").add_argument("name")
    commands.add_parser("emit").add_argument("name")
    hook = commands.add_parser("claude-hooks")
    hook.add_argument("action", choices=("install", "check", "uninstall"))
    hook.add_argument("--settings", type=Path, default=Path.home() / ".claude" / "settings.json")
    commands.add_parser("claude-event")
    grant = commands.add_parser("control-grant")
    grant.add_argument("client")
    grant.add_argument("project")
    grant.add_argument("scopes", nargs="*")
    share = commands.add_parser("control-share")
    share.add_argument("task")
    share.add_argument("client")
    share.add_argument("--remove", action="store_true")
    commands.add_parser("control-doctor")
    commands.add_parser("control-reconcile-git")
    archive = commands.add_parser("control-archive")
    archive.add_argument("client")
    archive.add_argument("operation")
    archive.add_argument("--verified", action="store_true")
    queue = commands.add_parser("control-queue")
    queue.add_argument("action", choices=("pause", "resume", "release"))
    queue.add_argument("--task")
    queue.add_argument("--verified-stopped", action="store_true")
    return cli


def workspace_security(root, config=None):
    paths = [root, root / "config.json", root / "agent.sqlite", root / "agent.sqlite-wal",
             root / "agent.sqlite-shm", *root.glob("*.publisher")]
    if config is not None:
        tls = tls_directory(root, config)
        paths.extend((tls, tls / "tls.key"))
    for path in paths:
        if path.is_symlink():
            raise ValueError("symbolic links are unsupported for private workspace entries")
        if os.name != "nt" and path.exists():
            info = path.stat()
            if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
                raise ValueError("workspace entries must be restricted to the current user")

    if os.name == "nt":
        script = ("$ErrorActionPreference='Stop'; "
                  "$sids=@('S-1-1-0','S-1-5-11','S-1-5-32-545','S-1-5-32-546'); "
                  "$rules=(Get-Acl -LiteralPath $env:DORMPANEL_AGENT_ACL_PATH).GetAccessRules("
                  "$true,$true,[System.Security.Principal.SecurityIdentifier]); "
                  "if($rules | Where-Object {$_.AccessControlType -eq 'Allow' -and "
                  "$_.IdentityReference.Value -in $sids}) { exit 3 }")
        env = dict(os.environ)
        for path in dict.fromkeys(paths):
            if not path.exists():
                continue
            env["DORMPANEL_AGENT_ACL_PATH"] = str(path)
            try:
                result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                                        env=env, timeout=4, capture_output=True,
                                        creationflags=subprocess.CREATE_NO_WINDOW, check=False)
            except (OSError, subprocess.TimeoutExpired):
                return "unverified"
            if result.returncode:
                return "broadAccess" if result.returncode == 3 else "unverified"
        return "noCommonBroadRules"
    return "ownerOnly"


def run(args, *, server_created=None):
    root = args.home.resolve()
    if args.command == "desktop":
        from .desktop import open_window
        open_window(root, args.start_hidden)
        return None
    if args.command == "init":
        if args.demo and root == DEFAULT.resolve():
            raise ValueError("demo requires a separate --home")
        init(root, args.lan, args.port, args.demo)
        return connectivity(root, {"lan": args.lan, "port": args.port})
    config = json.loads((root / "config.json").read_text(encoding="utf-8"))
    if args.command == "tls-public":
        return {"certificate": (tls_directory(root, config) / "tls.pem").read_text(encoding="ascii"),
                **connectivity(root, config)}
    security = None
    if args.command in ("serve", "doctor", "renew-tls", "maintain"):
        security = workspace_security(root, config)
        if security in ("broadAccess", "unverified"):
            print("Agent Bridge workspace ACL needs administrator review.", file=sys.stderr)
    if not 1 <= config["days"] <= 366 or not 32 <= config["diskMiB"] <= 8192 or not 1 <= config["scanSeconds"] <= 60:
        raise ValueError("invalid retention or budget")
    lan_address(config["lan"])
    if config["demo"] and config["adapters"]:
        raise ValueError("demo data may not use real adapters")
    adapters = [cls(config["adapters"].get(cls.id, root), cls.id in config["adapters"]) for cls in ADAPTERS]
    for adapter in adapters:
        adapter.public_labels = config.get("publicLabels") is True
    if args.command == "renew-tls":
        with server_lock(root):
            lan = None if args.local_only else args.lan or config["lan"]
            slot = uuid4().hex
            directory = root / slot
            directory.mkdir(mode=0o700)
            certificates(directory, lan)
            config.update(lan=lan, tlsSlot=slot)
            pending = root / f"config.{slot}.tmp"
            private_write(pending, json.dumps(config, indent=2).encode())
            os.replace(pending, root / "config.json")
        return connectivity(root, config)
    conn = connectivity(root, config)
    if args.command in ("emit", "claude-event"):
        raw = sys.stdin.buffer.read((1024 * 1024 if args.command == "claude-event" else MAX_INPUT) + 1)
        if args.command == "emit":
            if args.name == "claude-hook":
                raise ValueError("reserved publisher")
            decode(raw)
            return send(root, config, args.name, raw)
        from .hooks import report
        report(root, config, raw)
        return None
    store = Store(root / "agent.sqlite", config["diskMiB"])
    managed_config = config.get("managed", {})
    enable_managed = managed_config.get("enabled") is True
    if args.command.startswith("control-") or args.command == "serve" and enable_managed:
        from .managed import MAX_RECEIPTS, MAX_TASKS, Managed, archive_unknown, manage_scheduler, set_grants, share_task
        from .managed_providers import load_providers
        if args.command == "control-doctor" and not enable_managed:
            return {"enabled": False}
        if not enable_managed or config["demo"]:
            raise ValueError("managed execution is disabled")
        if args.command == "control-grant":
            if args.project not in managed_config["projects"]:
                raise ValueError("project not configured")
            Managed(store, managed_config, {})
            set_grants(store, args.client, args.project, args.scopes)
            return {"configured": True}
        if args.command == "control-share":
            share_task(store, args.task, args.client, not args.remove)
            return {"configured": True}
        if args.command == "control-archive":
            if not args.verified:
                raise ValueError("administrator verification required")
            archive_unknown(store, args.client, args.operation)
            return {"configured": True}
        if args.command == "control-queue":
            if args.action == "release" and (not args.task or not args.verified_stopped):
                raise ValueError("release requires administrator verification of stopped execution")
            manage_scheduler(store, args.action, args.task)
            return {"configured": True}
        providers, availability = load_providers(managed_config)
        managed = Managed(store, managed_config, providers)
        for project in managed.projects.values():
            for path in (project.root, project.worktrees):
                if path is not None and (path == root or path in root.parents or root in path.parents):
                    raise ValueError("managed workspaces and the private Bridge directory must be separate")
        if args.command == "control-reconcile-git":
            from .managed_git import reconcile
            with server_lock(root):
                reconcile(managed)
            with store.tx(False) as db:
                return {"isolated": [dict(row) for row in db.execute(
                    "SELECT id,project,state FROM managed_workspaces WHERE state='unknown' ORDER BY project,id")]}
        if args.command == "control-doctor":
            with store.tx(False) as db:
                return {"enabled": True, "providers": availability, "parallel": managed.total,
                        "paused": managed.paused(db),
                        "limits": {"jobs": MAX_TASKS, "receipts": MAX_RECEIPTS,
                                   "routineReceipts": MAX_RECEIPTS - min(768, MAX_RECEIPTS // 2)},
                        "jobs": dict(db.execute("SELECT state,COUNT(*) FROM managed_jobs GROUP BY state")),
                        "workspaces": dict(db.execute("SELECT state,COUNT(*) FROM managed_workspaces GROUP BY state")),
                        "requests": dict(db.execute("SELECT state,COUNT(*) FROM managed_requests GROUP BY state")),
                        "receipts": dict(db.execute("SELECT state,COUNT(*) FROM managed_receipts GROUP BY state"))}
        if security in ("broadAccess", "unverified"):
            raise ValueError("managed storage requires a private Bridge workspace")
    else:
        managed = None
    if args.command == "info":
        return dict(conn, version=VERSION, hostId=store.host, platform=platform.system(), demo=config["demo"])
    if args.command == "maintain":
        days = config["days"] if args.days is None else args.days
        if not 1 <= days <= config["days"]:
            raise ValueError("invalid maintenance retention")
        with server_lock(root):
            for _ in range(32):
                store.prune(days)
            with store.tx() as db:
                if db.execute("SELECT 1 FROM sqlite_master WHERE name='managed_jobs'").fetchone():
                    from .managed import Managed
                    for _ in range(32):
                        Managed.prune(db, int(datetime.now(timezone.utc).timestamp() * 1000))
            with store.connect() as db:
                db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                if args.compact:
                    db.execute("VACUUM")
                    db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        return store.diagnostics()
    if args.command == "doctor":
        import shutil
        from .hooks import event_types
        settings = Path.home() / ".claude" / "settings.json"
        hook_configured = (settings.is_file() and "claude-event" in settings.read_text(encoding="utf-8")
                           and (root / "claude-hook.publisher").is_file())
        return {"workspaceSecurity": security, "storage": store.diagnostics(),
                "adapters": {a.id: {"enabled": a.enabled, "directoryAvailable": a.root.is_dir() if a.enabled else None}
                             for a in adapters}, "codexExecutable": shutil.which("codex") is not None,
                "claudeExecutable": shutil.which("claude") is not None,
                "claudeHookConfigured": hook_configured, "claudeHookEvents": sorted(event_types)}
    if args.command == "pair":
        return dict(conn, hostId=store.host, version=VERSION, code=store.open_pairing(args.ack), expiresInSeconds=300)
    if args.command == "clients":
        with store.tx(False) as db:
            return [dict(row) for row in db.execute("SELECT id,label,ack FROM clients")]
    if args.command == "revoke":
        with store.tx() as db:
            return {"revoked": bool(db.execute("DELETE FROM clients WHERE id=?", (args.client,)).rowcount)}
    if args.command == "revoke-publisher":
        name = identifier(args.name)
        if name == "claude-hook":
            raise ValueError("use claude-hooks uninstall")
        with store.tx() as db:
            removed = bool(db.execute("DELETE FROM publishers WHERE id=?", (name,)).rowcount)
        (root / f"{name}.publisher").unlink(missing_ok=True)
        return {"revoked": removed}
    if args.command == "publisher":
        if config["demo"] or args.name == "claude-hook":
            raise ValueError("publisher unavailable")
        path = root / f"{identifier(args.name)}.publisher"
        if path.exists():
            raise ValueError("publisher secret already exists")
        private_write(path, store.publisher(args.name).encode("ascii"))
        return {"configured": True}
    if args.command == "claude-hooks":
        if config["demo"] or "claude" not in config["adapters"]:
            raise ValueError("Claude adapter unavailable")
        from .hooks import manage
        return manage(root, args.settings, args.action, store)
    if args.command == "serve":
        with server_lock(root):
            hosts = ["127.0.0.1"] + ([config["lan"]] if config["lan"] else [])
            sockets = []
            try:
                for host in hosts:
                    listener = socket.socket(socket.AF_INET6 if ":" in host else socket.AF_INET, socket.SOCK_STREAM)
                    sockets.append(listener)
                    if os.name == "nt":
                        listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                    else:
                        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    listener.bind((host, config["port"]))
                    listener.listen(64)
                server = uvicorn.Server(uvicorn.Config(
                    create_app(store, () if config["demo"] else adapters, config["days"], config["demo"],
                               config["scanSeconds"], host_label=config.get("hostLabel"),
                               public_labels=config.get("publicLabels") is True,
                               git_projects=config.get("gitProjects"), managed=managed,
                               public_queue_count=config.get("publicQueueCount") is True),
                    ssl_certfile=str(tls_directory(root, config) / "tls.pem"),
                    ssl_keyfile=str(tls_directory(root, config) / "tls.key"),
                    proxy_headers=False, access_log=False, ws="websockets", ws_max_size=1024,
                    ws_max_queue=1, ws_ping_interval=15, ws_ping_timeout=10, limit_concurrency=64,
                    timeout_keep_alive=5, timeout_graceful_shutdown=5,
                    ssl_ciphers="ECDHE+AESGCM:ECDHE+CHACHA20"))
                if server_created is not None:
                    server_created(server)
                server.run(sockets=sockets)
            finally:
                for listener in sockets:
                    listener.close()
        return None


def main():
    if os.name != "nt":
        os.umask(0o077)
    args = parser().parse_args()
    try:
        result = run(args)
        if result is not None:
            print(json.dumps(result, indent=2))
    except (ValueError, OSError, sqlite3.Error, BudgetError, KeyError, TypeError, RecursionError):
        if args.command == "claude-event":
            return 0
        print("Agent Bridge operation failed. Check configuration, authorization, storage and port availability.",
              file=sys.stderr)
        return 1
    except ImportError:
        if args.command != "desktop":
            raise
        print("Install the optional desktop dependency group to use this command.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
