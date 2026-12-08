import json
from pathlib import Path
import tempfile
import unittest

from dormpanel_agent.hooks import event_types, manage, report
from dormpanel_agent.store import Store


class HookInstallTest(unittest.TestCase):
    def test_preserves_existing_hooks_and_is_idempotent(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            settings = root / "claude" / "settings.json"
            settings.parent.mkdir()
            existing = {"hooks": {"PostToolUse": [{"matcher": "Edit", "hooks": [
                {"type": "command", "command": "user-command"}]}]}, "permissions": {"deny": ["Bash"]}}
            settings.write_text(json.dumps(existing))
            store = Store(root / "bridge.db")
            manage(root, settings, "install", store)
            installed = json.loads(settings.read_text())
            self.assertEqual(installed["permissions"], existing["permissions"])
            self.assertEqual(installed["hooks"]["PostToolUse"][0], existing["hooks"]["PostToolUse"][0])
            manage(root, settings, "install", store)
            self.assertEqual(installed, json.loads(settings.read_text()))
            self.assertEqual(manage(root, settings, "check", store)["configured"], sorted(event_types))
            self.assertTrue((root / "claude-hook.publisher").is_file())
            manage(root, settings, "uninstall", store)
            self.assertEqual(json.loads(settings.read_text()), existing)
            self.assertFalse((root / "claude-hook.publisher").exists())

    def test_hook_ignores_invalid_or_unanchored_event(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.assertIsNone(report(root, {"adapters": {"claude": directory}}, b'{"hook_event_name":"UserPromptSubmit"}'))
            self.assertIsNone(report(root, {"adapters": {"claude": directory}}, b'x' * (1024 * 1024 + 1)))
            payload = {"hook_event_name": "Stop", "session_id": "session"}
            self.assertIsNone(report(root, {"adapters": {"claude": directory}}, json.dumps(payload).encode()))
