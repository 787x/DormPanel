from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from fastapi.testclient import TestClient

from dormpanel_agent.git_projects import GitProjects, GitUnavailable
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


@unittest.skipUnless(shutil.which("git"), "Git required")
class GitProjectsTest(unittest.TestCase):
    def git(self, repo, *args):
        subprocess.run(["git", "-C", str(repo), *args], stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, check=True)

    def setUp(self):
        self.fixture = tempfile.TemporaryDirectory()
        self.addCleanup(self.fixture.cleanup)
        self.root = Path(self.fixture.name).resolve()
        self.repo = self.root / "approved"
        self.repo.mkdir()
        self.git(self.repo, "init", "-b", "private-branch")
        (self.repo / "tracked.txt").write_text("baseline\n")
        self.git(self.repo, "add", "tracked.txt")
        self.git(self.repo, "-c", "user.email=fixture@example.invalid", "-c", "user.name=fixture", "commit", "-m", "fixture")
        (self.repo / "tracked.txt").write_text("baseline\nchange\n")
        (self.repo / "private-file.txt").write_text("private text\n")
        self.git(self.repo, "config", "core.fsmonitor", str(self.repo / "unavailable-helper"))
        self.git(self.repo, "config", "diff.external", str(self.repo / "unavailable-helper"))

    def test_current_counts_and_privacy(self):
        service = GitProjects({"project": str(self.repo)}, "host")
        result = service.query("project")
        self.assertEqual((result["changed"], result["untracked"]), (1, 1))
        self.assertEqual((result["insertions"], result["deletions"]), (1, 0))
        self.assertTrue(result["diffAvailable"])
        self.assertTrue(result["dirty"])
        self.assertEqual(result["verification"], "UNKNOWN")
        self.assertIsNone(result["branch"])
        self.assertNotIn("private-file.txt", repr(result))
        self.assertNotIn(str(self.repo), repr(result))
        self.assertIsNone(service.query("other"))
        self.assertEqual(GitProjects({"project": str(self.repo)}, "host", True).query("project")["branch"], "private-branch")

    def test_linked_worktree_identity_and_bounded_failures(self):
        linked = self.root / "linked"
        self.git(self.repo, "worktree", "add", "--detach", str(linked), "HEAD")
        service = GitProjects({"project": str(self.repo), "linked": str(linked), "bad": str(self.root)}, "host")
        main, other = service.query("project"), service.query("linked")
        self.assertEqual(main["repositoryId"], other["repositoryId"])
        self.assertNotEqual(main["worktreeId"], other["worktreeId"])
        self.assertIsNone(other["branch"])
        self.assertFalse(other["dirty"])
        with self.assertRaises(GitUnavailable):
            service.query("bad")

    def test_repository_excludes_match_native_git_and_missing_index_is_unknown(self):
        (self.repo / ".gitignore").write_text("ignored-by-file.txt\n", encoding="utf-8")
        (self.repo / ".git" / "info" / "exclude").write_text("ignored-locally.txt\n", encoding="utf-8")
        for name in ("ignored-by-file.txt", "ignored-locally.txt"):
            (self.repo / name).write_text("ignored\n", encoding="utf-8")
        self.git(self.repo, "add", "tracked.txt")
        (self.repo / "tracked.txt").write_text("later unstaged change\n", encoding="utf-8")
        native = subprocess.check_output(["git", "-C", str(self.repo), "-c", "core.fsmonitor=false",
                                         "status", "--porcelain=v2", "-z", "--untracked-files=all"])
        result = GitProjects({"repo": str(self.repo)}, "host").query("repo")
        self.assertEqual(result["untracked"], sum(row.startswith(b"? ") for row in native.split(b"\x00")))
        self.assertEqual(result["staged"], 1)
        self.assertEqual(result["statusCoverage"], "PARTIAL")
        self.assertIn("SUBMODULES_OMITTED", result["coverageGaps"])
        self.assertIn("GLOBAL_IGNORE_OMITTED", result["coverageGaps"])
        (self.repo / ".git" / "index").unlink()
        with self.assertRaises(GitUnavailable):
            GitProjects({"repo": str(self.repo)}, "host").query("repo")

    def test_route_checks_observe_and_project_allowlist(self):
        store = Store(self.root / "bridge.sqlite")
        code = store.open_pairing(False)
        grant = store.pair(code, "test-client")
        token = {"Authorization": "Bearer " + grant["token"]}
        with TestClient(create_app(store, git_projects={"project": str(self.repo)}), base_url="https://testserver") as client:
            route = "/v1/projects/project/git"
            self.assertEqual(client.get(route).status_code, 401)
            self.assertEqual(client.get("/v1/projects/other/git", headers=token).status_code, 404)
            self.assertEqual(client.get(route, headers=token, params={"path": str(self.root)}).status_code, 400)
            self.assertTrue(client.get(route, headers=token).json()["dirty"])
            self.assertEqual(client.get("/v1/health").json()["hostId"], store.host)
