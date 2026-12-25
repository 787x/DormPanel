import os
import unittest
from unittest.mock import patch

from plan import ALL, SYNC, plan, select


class SelectionTest(unittest.TestCase):
    def test_docs(self):
        self.assertEqual(select(["README.md", "docs/guide.md"]), set())

    def test_modules(self):
        self.assertEqual(select(["homeassistant/tests/a.py"]), {"ha", "security"})
        self.assertEqual(select(["fnos-app/web/a.js"]), {"fnos", "security"})
        self.assertEqual(select(["app/src/main/res/layout/a.xml"]), {"android", "panel", "security"})
        self.assertIn("phone", select(["phone-app/src/a.kt"]))

    def test_shared_and_mixed(self):
        for path in ("fnos-app/src/graph.mjs", "app/src/Database.kt",
                     "schedule-core/src/a.kt", "tools/sync_v3_vectors.py"):
            self.assertTrue(SYNC <= select([path]), path)
        self.assertTrue({"ha", "bridge", "android"} <= select(["agent-bridge/a", "homeassistant/b"]))
        self.assertEqual(select([".github/workflows/ci.yml"]), ALL)

    def test_modes(self):
        for mode, expected in [("all", ALL), ("sync", SYNC), ("security", {"security"}),
                               ("main", {"sync"})]:
            with patch.dict(os.environ, MODE=mode):
                self.assertEqual(plan(), expected)
