"""Agent projection and event evidence without requiring an installed HA runtime."""

import importlib.util
from pathlib import Path
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import patch

module = Path(__file__).resolve().parents[1] / "custom_components" / "dormpanel" / "agent_source.py"
spec = importlib.util.spec_from_file_location("agent_source_fixture", module)
source = importlib.util.module_from_spec(spec)


class Evidence:
    def __init__(self, *_):
        self.data = {}
        self.fail = False

    async def async_save(self, seen):
        if self.fail:
            raise OSError("simulated persistence failure")
        self.data = seen


mock_storage = ModuleType("homeassistant.helpers.storage")
mock_storage.Store = Evidence
with patch.dict("sys.modules", {"homeassistant.helpers.storage": mock_storage}):
    spec.loader.exec_module(source)


class AgentSourceTest(unittest.IsolatedAsyncioTestCase):
    def test_observation_budgets_and_unknown_samples(self):
        active = {"observation": "ACTIVE", "requests": [{"kind": "INPUT"}, {"kind": "PERMISSION"}]}
        stale = {"observation": "STALE", "requests": [{"kind": "PERMISSION"}]}
        state = source.metrics({"tasks": [active, stale], "managedQueued": 0, "hostQueued": 3}, {})
        self.assertEqual((state["active"], state["approval"], state["input"], state["queued"]), (1, 1, 1, 3))
        self.assertIsNone(state["tokens"])
        self.assertTrue(state["partial"])
        self.assertIsNone(source.metrics({"managedQueued": 0}, {})["queued"])

    async def test_deduplication_is_durable_before_automation_and_rechecks_original_request(self):
        bus = []
        watch = source.AgentSource(SimpleNamespace(bus=SimpleNamespace(async_fire=lambda *event: bus.append(event))),
                                   {"hostId": "source-A"})
        alert = {"id": "alert-A", "taskId": "task-A", "provider": "codex", "kind": "PERMISSION",
                 "requestId": "request-A", "time": 100}
        task = {"taskId": "task-A", "observation": "ACTIVE", "requests": []}
        current = {"referenceTime": 200, "alerts": [alert], "tasks": [task]}
        await watch.publish(alert, current)
        self.assertFalse(bus)
        task["requests"].append({"requestId": "request-A", "kind": "PERMISSION"})
        watch.store.fail = True
        with self.assertRaises(OSError):
            await watch.publish(alert, current)
        self.assertFalse(bus)
        watch.store.fail = False
        await watch.publish(alert, current)
        await watch.publish(alert, current)
        self.assertEqual(watch.store.data, {"alert-A": 100})
        self.assertEqual(len(bus), 1)
        self.assertEqual(bus[0], ("dormpanel_agent_alert", {
            "host_id": "source-A", "provider": "codex", "task_id": "task-A",
            "event_id": "alert-A", "kind": "PERMISSION", "time": 100,
        }))
