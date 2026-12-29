import os
import unittest
from unittest.mock import patch

from plan import ALL, SYNC, plan, select


class SelectionTest(unittest.TestCase):
    def test_docs(self):
        self.assertEqual(select(["README.md", "docs/guide.md", "LICENSE", "fnos-app/README.md"]), set())
        self.assertEqual(select(["README.md", "homeassistant/a.py"]), {"ha", "security"})

    @patch.dict(os.environ, MODE="main", BASE="before", HEAD="after")
    @patch("plan.subprocess.check_output")
    def test_main_push(self, diff):
        diff.return_value = b"docs/guide.md\0LICENSE\0fnos-app/README.md\0"
        self.assertEqual(plan(), set())
        self.assertEqual(diff.call_args.args[0][-1], "before..after")
        for paths in [b"homeassistant/a.py\0", b"app/a.kt\0docs/a.md\0", b""]:
            diff.return_value = paths
            self.assertEqual(plan(), ALL)
        with patch.dict(os.environ, BASE="0" * 40):
            self.assertEqual(plan(), ALL)

    def test_modules(self):
        self.assertEqual(select(["homeassistant/tests/a.py"]), {"ha", "security"})
        self.assertEqual(select(["agent-bridge-rs/src/main.rs"]), {"bridge", "security"})
        self.assertEqual(select(["fnos-app/web/a.js"]), {"fnos", "security"})
        self.assertEqual(select(["sync-server/src/server.mjs"]), {"sync_server", "security"})
        self.assertEqual(select(["app/src/main/res/layout/a.xml"]), {"android", "panel", "security"})
        self.assertIn("phone", select(["phone-app/src/a.kt"]))

    def test_shared_and_mixed(self):
        for path in ("fnos-app/src/graph.mjs", "app/src/Database.kt",
                     "schedule-core/src/a.kt", "tools/sync_v3_vectors.py"):
            self.assertTrue(SYNC <= select([path]), path)
        self.assertTrue({"ha", "bridge", "android"} <= select(["agent-bridge/a", "homeassistant/b"]))
        self.assertEqual(select([".github/workflows/ci.yml"]), ALL)

    def test_modes(self):
        for mode, expected in [("all", ALL), ("sync", SYNC), ("security", {"security"})]:
            with patch.dict(os.environ, MODE=mode):
                self.assertEqual(plan(), expected)
