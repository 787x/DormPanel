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
store = Store(root / "agent.sqlite", window=8)

if action == "setup":
    private_write(root / "test.publisher", store.publisher("test").encode("ascii"))
    print(json.dumps(dict(connectivity(root, config), hostId=store.host, code=store.open_pairing(ack=True))))
elif action == "serve":
    uvicorn.run(create_app(store), host="127.0.0.1", port=config["port"],
                ssl_certfile=str(root / "tls.pem"), ssl_keyfile=str(root / "tls.key"),
                proxy_headers=False, access_log=False, ws="websockets", ws_max_size=1024)
elif action == "publish":
    index, kind, turn = params[:3]
    options = json.loads(base64.urlsafe_b64decode(params[3])) if len(params) > 3 else {}
    print(json.dumps(send(root, config, "test", encode({
        "version": 1, "id": f"event-{turn}-{index}", "sessionId": "same-session", "turnId": turn,
        "time": clock(), "type": kind, "order": int(index), "data": options,
    }).encode("ascii"))))
elif action == "revoke":
    with store.tx() as db:
        db.execute("DELETE FROM clients WHERE id=?", (params[0],))
elif action == "pair":
    print(json.dumps({"code": store.open_pairing(ack=True)}))
