import asyncio
from pathlib import Path
import tempfile
import unittest

from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


class BackpressureTest(unittest.IsolatedAsyncioTestCase):
    async def test_write_timeout_closes_only_stalled_socket(self):
        with tempfile.TemporaryDirectory() as root:
            store = Store(Path(root) / "agent.sqlite")
            client = store.pair(store.open_pairing(), "slow")
            other = store.pair(store.open_pairing(), "fast")
            app = create_app(store)
            snapshot = store.snapshot(client["clientId"])
            endpoint = next(route.endpoint for route in app.routes
                            if route.path == "/v1/events" and route.name == "subscribe")
            entered = asyncio.Event()
            done = asyncio.Event()

            class Socket:
                class url:
                    scheme = "wss"
                query_params = {"epoch": snapshot["epoch"], "cursor": str(snapshot["cursor"])}

                def __init__(self, value, slow):
                    self.headers = {"authorization": "Bearer " + value["token"]}
                    self.slow = slow
                    self.code = None
                    self.frames = []

                async def accept(self):
                    pass

                async def send_json(self, frame):
                    if self.slow:
                        entered.set()
                        await asyncio.Event().wait()
                    self.frames.append(frame)
                    if frame["type"] == "ready":
                        done.set()

                async def receive(self):
                    if self.slow:
                        await asyncio.Event().wait()
                    await done.wait()
                    return {"type": "websocket.disconnect"}

                async def close(self, code=1000):
                    self.code = code

            slow, fast = Socket(client, True), Socket(other, False)
            task = asyncio.create_task(endpoint(slow))
            await asyncio.wait_for(entered.wait(), 1)
            with store.tx() as db:
                next_seq = store.publish(db, {"type": "host.status"})
            await asyncio.wait_for(endpoint(fast), 1)
            await asyncio.wait_for(task, 5)
            self.assertEqual(fast.frames[0]["seq"], next_seq)
            self.assertEqual(fast.frames[-1]["cursor"], next_seq)
            self.assertEqual(slow.code, 1013)
