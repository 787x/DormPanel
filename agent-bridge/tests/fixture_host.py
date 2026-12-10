"""An isolated real TLS bridge used by the Kotlin integration test."""
import base64
import json
from pathlib import Path
import socket
import sys

import uvicorn

from dormpanel_agent.cli import connectivity, init, private_write, send
from dormpanel_agent.protocol import clock, encode
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store

action, directory, *params = sys.argv[1:]
root = Path(directory)
if action == "setup":
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    init(root, None, port, False)

config = json.loads((root / "config.json").read_text())
class FixtureStore(Store):
    def batch(self, epoch, cursor, client):
        result = super().batch(epoch, cursor, client)
        injection = root / "inject-at-first-batch"
        if result[0] == "ok" and result[2] and injection.exists():
            turn, order = injection.read_text().split()
            injection.unlink()
            with self.tx() as db:
                self.ingest(db, event(int(order), "approval.requested", turn, {"callId": "boundary-new"}),
                            "custom", "test")
        return result


def event(index, kind, turn, options):
    return {"version": 1, "id": f"event-{turn}-{index}", "sessionId": "same-session", "turnId": turn,
            "time": clock(), "type": kind, "order": int(index), "data": options}


store = FixtureStore(root / "agent.sqlite", window=256 if root.name == "b" else 8)

if action == "setup":
    private_write(root / "test.publisher", store.publisher("test").encode("ascii"))
    print(json.dumps(dict(connectivity(root, config), hostId=store.host, code=store.open_pairing(ack=True))))
elif action == "serve":
    app = create_app(store)
    async def instrument(scope, receive, send_frame):
        if any(key == b"authorization" for key, _ in scope.get("headers", [])):
            with (root / "authenticated-requests").open("ab") as stream:
                stream.write(b"1")
        await app(scope, receive, send_frame)

    uvicorn.run(instrument, host="127.0.0.1", port=config["port"],
                ssl_certfile=str(root / "tls.pem"), ssl_keyfile=str(root / "tls.key"),
                proxy_headers=False, access_log=False, ws="websockets", ws_max_size=1024)
elif action == "publish":
    index, kind, turn = params[:3]
    options = json.loads(base64.urlsafe_b64decode(params[3])) if len(params) > 3 else {}
    print(json.dumps(send(root, config, "test", encode(event(index, kind, turn, options)).encode("ascii"))))
elif action == "inject":
    (root / "inject-at-first-batch").write_text(" ".join(params))
elif action == "burst":
    first, count, turn = params
    with store.tx() as db:
        for index in range(int(first), int(first) + int(count)):
            seq = store.ingest(db, event(index, "task.updated", turn, {"state": "WORKING"}), "custom", "test")
    print(json.dumps({"seq": seq}))
elif action == "wait-batch":
    first, turn = params
    with store.tx() as db:
        for index, (kind, extra) in enumerate((("approval.requested", {}), ("approval.resolved", {}),
                                                ("task.updated", {"state": "WAITING_USER"})), int(first)):
            seq = store.ingest(db, event(index, kind, turn, {"callId": "shared-kind", **extra}), "custom", "test")
    print(json.dumps({"seq": seq}))
elif action == "age":
    with store.tx() as db:
        db.execute("UPDATE active_tasks SET observed=? WHERE task=?", (clock() - 600_000, params[0]))
    store.sweep_activity()
    with store.tx(False) as db:
        print(json.dumps({"seq": store.head(db)}))
elif action == "revoke":
    with store.tx() as db:
        db.execute("DELETE FROM clients WHERE id=?", (params[0],))
elif action in ("pair", "pair-observe"):
    print(json.dumps({"code": store.open_pairing(ack=action == "pair")}))
