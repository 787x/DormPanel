"""Restricted local Git operations for explicitly configured projects."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from uuid import uuid4

from .git_projects import GitProjects, GitUnavailable, directory, linked_metadata, metadata
from .managed import ControlError, audit, require
from .protocol import clock, identifier

BRANCH = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_/.-]{0,127}\Z")
COMMIT = re.compile(r"[a-f0-9]{40}\Z")
CONFIG_KEY = re.compile(r"(?:core\.(?:repositoryformatversion|filemode|bare|logallrefupdates|symlinks|ignorecase|autocrlf)|"
                        r"(?:remote|branch)\.[\w./-]+\.(?:url|fetch|remote|merge))\Z")
OUTPUT = 64 * 1024


@contextmanager
def git_slot(service):
    if not service.git_gate.acquire(blocking=False):
        raise ControlError(503, "workspace Git is busy")
    try:
        yield
    finally:
        service.git_gate.release()


class GitCommandFailed(Exception):
    pass


class Git:
    def __init__(self, project):
        self.root = directory(project.root)
        self.executable = shutil.which("git")
        if not self.executable:
            raise GitUnavailable()
        git, common = linked_metadata(self.root)
        if git != common or git != self.root / ".git":
            raise GitUnavailable()
        for name in ("objects/info/alternates", "objects/info/http-alternates", "config.worktree",
                     "refs/replace", "info/grafts"):
            path = git / name
            if path.exists() or path.is_symlink():
                raise GitUnavailable()
        directory(git / "objects")
        metadata(git / "config", OUTPUT)
        values = self.run(self.root, "config", "--local", "--no-includes", "--null", "--list")
        for line in values.decode("utf-8").strip("\0").split("\0"):
            key, _, value = line.partition("\n")
            if not CONFIG_KEY.fullmatch(key) or key == "core.repositoryformatversion" and value != "0":
                raise GitUnavailable()

    def run(self, cwd, *args, launch_guard=None):
        directory(cwd)
        inherit = ("SYSTEMROOT", "WINDIR", "PATH", "TMP", "TEMP")
        env = {key: os.environ[key] for key in inherit if key in os.environ}
        env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_TERMINAL_PROMPT="0",
                   GIT_NO_LAZY_FETCH="1", GIT_NO_REPLACE_OBJECTS="1", GIT_LITERAL_PATHSPECS="1",
                   GIT_PROTOCOL_FROM_USER="0", GIT_OPTIONAL_LOCKS="0", LC_ALL="C")
        with tempfile.TemporaryDirectory(prefix="dormpanel-git-admin-") as scratch:
            env.update(HOME=scratch, USERPROFILE=scratch, XDG_CONFIG_HOME=scratch)
            hooks = str(Path(scratch) / "hooks-disabled")
            command = [self.executable, "--no-pager", "-c", f"core.hooksPath={hooks}",
                "-c", "core.fsmonitor=false", "-c", "core.symlinks=false", "-c", "submodule.recurse=false",
                "-c", "protocol.allow=never", *args]
            with launch_guard() if launch_guard else nullcontext():
                process = subprocess.Popen(command, cwd=cwd, env=env,
                    stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                    creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
            with process:
                with ThreadPoolExecutor(max_workers=1) as pool:
                    try:
                        data = pool.submit(process.stdout.read, OUTPUT + 1).result(12)
                        if len(data) > OUTPUT:
                            raise GitUnavailable()
                        if process.wait(2):
                            raise GitCommandFailed()
                        return data
                    except TimeoutError as exc:
                        raise GitUnavailable() from exc
                    finally:
                        if process.poll() is None:
                            process.kill()

    def ref(self, name):
        if not isinstance(name, str) or not (COMMIT.fullmatch(name) or BRANCH.fullmatch(name)):
            raise ValueError("invalid local base")
        ref = name if COMMIT.fullmatch(name) else "refs/heads/" + name
        return self.run(self.root, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}").decode().strip()

    def registered(self):
        data = self.run(self.root, "worktree", "list", "--porcelain", "-z").decode("utf-8").split("\0")
        return {Path(row[9:]) for row in data if row.startswith("worktree ")}


def prepare(service, db, client, action, data):
    if data.get("confirm") is not True:
        raise ControlError(400, "explicit worktree confirmation required")
    if action == "worktreeCreate":
        project = identifier(data["project"])
        require(db, client, project, "git_write")
        cfg = service.projects.get(project)
        if not cfg or not cfg.worktrees:
            raise ControlError(404, "worktree creation unavailable")
        base = data.get("base", cfg.base)
        if not isinstance(base, str) or not (COMMIT.fullmatch(base) or BRANCH.fullmatch(base)):
            raise ValueError()
        if db.execute("SELECT COUNT(*) FROM managed_workspaces WHERE project=? AND state!='removed'", (project,)).fetchone()[0] >= 8:
            raise ControlError(503, "project workspace budget exhausted")
        workspace = "dp-" + uuid4().hex
        db.execute("INSERT INTO managed_workspaces VALUES (?,?,?,'create_prepared')", (workspace, project, base))
        return project, workspace, (action, workspace, base)
    workspace = identifier(data["workspace"])
    if workspace in service.projects:
        raise ControlError(403, "existing workspaces cannot be removed")
    project, _ = service.workspace(db, workspace)
    require(db, client, project, "git_write")
    if db.execute("""SELECT 1 FROM managed_jobs WHERE workspace=? AND (ended IS NULL OR state='unknown' AND released=0)""",
                  (workspace,)).fetchone():
        raise ControlError(409, "workspace in use")
    db.execute("UPDATE managed_workspaces SET state='remove_prepared' WHERE id=?", (workspace,))
    return project, workspace, (action, workspace, None)


def execute(service, client, project, operation, action, workspace, base):
    try:
        with git_slot(service):
            mutate(service, client, project, operation, action, workspace, base)
    except ControlError as error:
        with service.store.tx() as db:
            finish(service, db, client, operation, workspace, "removed" if base is not None else "ready",
                   "failed", error.reason)
    service.wake()


def finish(service, db, client, operation, workspace, state, outcome, reason):
    db.execute("UPDATE managed_workspaces SET state=? WHERE id=?", (state, workspace))
    service.finish_receipt(client, operation, outcome, reason, db)


def recover_prepared(service, db):
    rows = db.execute("""SELECT w.id,w.state,r.owner,r.id AS operation FROM managed_workspaces w
        JOIN managed_receipts r ON r.target=w.id AND r.state='dispatching'
        WHERE (w.state='create_prepared' AND r.action='worktreeCreate')
           OR (w.state='remove_prepared' AND r.action='worktreeRemove')""").fetchall()
    for row in rows:
        state = "removed" if row["state"] == "create_prepared" else "ready"
        finish(service, db, row["owner"], row["operation"], row["id"], state, "failed", "restart_before_git_dispatch")


def mutate(service, client, project, operation, action, workspace, base):
    cfg = service.projects[project]
    path = cfg.worktrees / workspace
    original = "removed" if base is not None else "ready"
    state, outcome, reason = original, "failed", "git_preflight_failed"
    def begin(expected, started, sha=None):
        with service.store.tx() as db:
            require(db, client, project, "git_write")
            receipt = db.execute("""SELECT 1 FROM managed_receipts WHERE owner=? AND id=? AND
                target=? AND action=? AND state='dispatching'""", (client, operation, workspace, action)).fetchone()
            if not receipt or not db.execute("""UPDATE managed_workspaces SET state=?,base=COALESCE(?,base)
                WHERE id=? AND project=? AND state=?""", (started, sha, workspace, project, expected)).rowcount:
                raise ControlError(409, "git_intent_changed")
    def authorize():
        with service.store.tx(False) as db:
            require(db, client, project, "git_write")
    @contextmanager
    def launch_guard():
        with service.store.tx() as db:
            require(db, client, project, "git_write")
            expected = "creating" if base is not None else "removing"
            if not db.execute("""SELECT 1 FROM managed_workspaces w JOIN managed_receipts r ON r.target=w.id
                WHERE w.id=? AND w.project=? AND w.state=? AND r.owner=? AND r.id=? AND r.state='dispatching'""",
                              (workspace, project, expected, client, operation)).fetchone():
                raise ControlError(409, "git_intent_changed")
            yield
    try:
        authorize()
        directory(cfg.worktrees)
        git = Git(cfg)
        if action == "worktreeCreate":
            if path.exists() or path.is_symlink():
                raise ValueError()
            sha = git.ref(base)
            # Ref creation and checkout have independent failure windows. Preserve
            # anything Git already created and quarantine it if verification fails.
            begin("create_prepared", "creating", sha)
            state, outcome, reason = "unknown", "unknown", "git_result_unverified"
            git.run(git.root, "worktree", "add", "--no-track", "-b", "dormpanel/" + workspace, "--", str(path), sha,
                    launch_guard=launch_guard)
            head = git.run(path, "rev-parse", "HEAD").decode().strip()
            if path in git.registered() and head == sha:
                state, outcome, reason = "ready", "observed", None
        else:
            worktree, common = linked_metadata(directory(path))
            if common != git.root / ".git" or worktree == common or path not in git.registered():
                state, reason = "unknown", "git_workspace_identity_unverified"
                return
            changes = git.run(path, "status", "--porcelain=v1", "--untracked-files=all", "--ignored", "-z")
            if changes:
                state, outcome, reason = "ready", "failed", "worktree_has_local_files"
            else:
                begin("remove_prepared", "removing")
                state, outcome, reason = "unknown", "unknown", "git_result_unverified"
                git.run(git.root, "worktree", "remove", "--", str(path), launch_guard=launch_guard)
                if path not in git.registered() and not path.exists():
                    state, outcome, reason = "removed", "observed", None
    except ControlError as exc:
        state, outcome, reason = original, "failed", exc.reason
    except (ValueError, OSError, GitUnavailable, GitCommandFailed, subprocess.SubprocessError):
        pass
    finally:
        with service.store.tx() as db:
            finish(service, db, client, operation, workspace, state, outcome, reason)


def reconcile(service):
    """Verify interrupted Git intents against registered Worktrees and exact targets."""
    with service.store.tx(False) as db:
        pending = db.execute("""SELECT w.*,r.owner,r.id AS operation,r.action,r.binding,r.state AS receipt_state
             FROM managed_workspaces w JOIN managed_receipts r ON r.target=w.id
             WHERE w.state='unknown' AND r.state IN ('unknown','failed') AND r.action IN ('worktreeCreate','worktreeRemove')
             AND r.rowid=(SELECT rr.rowid FROM managed_receipts rr WHERE rr.target=w.id ORDER BY rr.time DESC,rr.rowid DESC LIMIT 1)
             ORDER BY r.updated DESC""").fetchall()
    for row in pending:
        cfg = service.projects.get(row["project"])
        if not cfg or not cfg.worktrees:
            continue
        workspace = row["id"]
        path = cfg.worktrees / workspace
        state, outcome = None, "observed"
        try:
            with git_slot(service):
                directory(cfg.worktrees)
                git = Git(cfg)
                registered = git.registered()
                if row["action"] == "worktreeRemove":
                    if path not in registered and not path.exists() and not path.is_symlink():
                        state = "removed"
                    elif path in registered and row["receipt_state"] == "failed":
                        worktree, common = linked_metadata(directory(path))
                        branch = git.run(path, "symbolic-ref", "HEAD").decode().strip()
                        if worktree != common and common == cfg.root / ".git" and branch == "refs/heads/dormpanel/" + workspace:
                            state, outcome = "ready", "failed"
                elif COMMIT.fullmatch(row["base"]) and path in registered:
                    _, common = linked_metadata(directory(path))
                    if common != cfg.root / ".git":
                        continue
                    head = git.run(path, "rev-parse", "HEAD").decode().strip()
                    branch = git.run(path, "symbolic-ref", "HEAD").decode().strip()
                    if head == row["base"] and branch == "refs/heads/dormpanel/" + workspace:
                        state = "ready"
                elif row["receipt_state"] == "failed" and path not in registered and not path.exists() and not path.is_symlink():
                    refs = git.run(git.root, "for-each-ref", "--format=%(refname)", "refs/heads/dormpanel/" + workspace)
                    if not refs:
                        state, outcome = "removed", "failed"
        except (ControlError, OSError, ValueError, GitUnavailable, GitCommandFailed, subprocess.SubprocessError):
            continue
        if state:
            with service.store.tx() as db:
                if not db.execute("UPDATE managed_workspaces SET state=? WHERE id=? AND state='unknown'",
                                  (state, workspace)).rowcount:
                    continue
                if outcome == "observed":
                    db.execute("""UPDATE managed_receipts SET state='observed',reason=NULL,updated=?
                               WHERE owner=? AND id=? AND state IN ('unknown','failed')""", (clock(), row["owner"], row["operation"]))
                audit(db, row["owner"], row["action"], row["project"], workspace, row["operation"],
                      row["binding"], "observed_after_restart" if outcome == "observed" else "preflight_failure_reconciled")
                service.change(db, row["owner"])
            service.wake()


def inspect(service, client, workspace, diff=False):
    with git_slot(service):
        return describe(service, client, workspace, diff)


def describe(service, client, workspace, diff):
    with service.store.tx(False) as db:
        project, path = service.workspace(db, workspace)
        require(db, client, project, "task_control")
        if diff:
            require(db, client, project, "session_content")
        cfg = service.projects[project]
        if diff and not cfg.diff_paths:
            raise ControlError(403, "diff disabled")
        rows = db.execute("SELECT id,state FROM managed_workspaces WHERE project=? AND state!='removed' ORDER BY id",
                          (project,)).fetchall()
        jobs = db.execute("""SELECT id,state FROM managed_jobs WHERE owner=? AND workspace=?
                             ORDER BY created DESC LIMIT 8""", (client, workspace)).fetchall()
    try:
        git = Git(cfg)
        if workspace != project:
            linked, common = linked_metadata(directory(path))
            if linked == common or common != cfg.root / ".git" or path not in git.registered():
                raise GitUnavailable()
        result = GitProjects({}, service.store.host).scan(directory(path))
        branches = git.run(git.root, "for-each-ref", "--count=64", "--format=%(refname:short)", "refs/heads")
        result["branches"] = branches.decode("utf-8", errors="replace").splitlines()
        result["managedWorktrees"] = [dict(row) for row in rows]
        result["registeredWorktreeCount"] = len(git.registered())
        result["recentOwnedJobs"] = [dict(row) for row in jobs]
        if diff:
            patch = git.run(path, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                            "--ignore-submodules=all", "HEAD", "--", *cfg.diff_paths)
            result["diff"] = patch.decode("utf-8", errors="replace")
        return result
    except (OSError, ValueError, GitUnavailable, GitCommandFailed, subprocess.SubprocessError):
        raise ControlError(503, "workspace Git information unavailable") from None
