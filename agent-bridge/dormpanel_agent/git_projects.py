"""Bounded, on-demand Git queries for operator-approved project IDs."""
from concurrent.futures import ThreadPoolExecutor, TimeoutError as ReadTimeout
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time

from .protocol import clock, display_text, identifier, stable

OUTPUT_LIMIT = 256 * 1024
INDEX_LIMIT = 24 * 1024 * 1024
REF_LIMIT = 4 * 1024 * 1024
IGNORE_LIMIT = 128 * 1024


class GitUnavailable(Exception):
    """Return a fixed error without exposing local paths or process output."""


def metadata(path, limit, optional=False):
    if not path.exists() and optional and not path.is_symlink():
        return None
    if path.is_symlink() or not path.is_file():
        raise GitUnavailable()
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise GitUnavailable()
    return data


def directory(path):
    if path.is_symlink() or not path.is_dir() or path.resolve() != path:
        raise GitUnavailable()
    return path


def linked_metadata(root):
    pointer = root / ".git"
    if pointer.is_dir():
        return directory(pointer), directory(pointer)
    marker = metadata(pointer, 4096).decode("utf-8").strip()
    if not marker.startswith("gitdir: "):
        raise GitUnavailable()
    gitdir = directory((root / marker[8:]).resolve(strict=True))
    common = directory((gitdir / metadata(gitdir / "commondir", 4096).decode("utf-8").strip()).resolve(strict=True))
    backlink = metadata(gitdir / "gitdir", 4096).decode("utf-8").strip()
    if gitdir.parent != common / "worktrees" or (gitdir / backlink).resolve(strict=True) != pointer:
        raise GitUnavailable()
    return gitdir, common


def run(git, scratch, root, objects, budget, *args, optional=False):
    # Start in the private metadata directory. The real repository config, hooks,
    # external diff and filters are absent from the Git process.
    inherit = ("SYSTEMROOT", "WINDIR", "PATH", "LANG", "LC_ALL", "TMP", "TEMP")
    env = {key: os.environ[key] for key in inherit if key in os.environ}
    env.update(HOME=str(scratch), USERPROFILE=str(scratch), XDG_CONFIG_HOME=str(scratch),
               GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull,
               GIT_OPTIONAL_LOCKS="0", GIT_TERMINAL_PROMPT="0", GIT_NO_LAZY_FETCH="1",
               GIT_OBJECT_DIRECTORY=str(objects), GIT_LITERAL_PATHSPECS="1", LC_ALL="C")
    remaining = budget - time.monotonic()
    if remaining <= 0:
        raise GitUnavailable()
    with subprocess.Popen([git, "--no-pager", "--no-optional-locks", "--git-dir", str(scratch),
                           "--work-tree", str(root), *args], cwd=scratch, env=env,
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0) as process:
        with ThreadPoolExecutor(max_workers=1) as executor:
            reading = executor.submit(process.stdout.read, OUTPUT_LIMIT + 1)
            try:
                result = reading.result(remaining)
                if len(result) > OUTPUT_LIMIT:
                    raise GitUnavailable()
                code = process.wait(timeout=max(0.01, budget - time.monotonic()))
            except (ReadTimeout, subprocess.TimeoutExpired) as exc:
                raise GitUnavailable() from exc
            finally:
                if process.poll() is None:
                    process.kill()
        if code and not optional:
            raise GitUnavailable()
        return result if code == 0 else None


def summarize_status(raw):
    changed = staged = untracked = conflicted = 0
    for row in raw.split(b"\0"):
        if row.startswith(b"? "):
            untracked += 1
        elif row.startswith(b"u "):
            conflicted += 1
        elif row.startswith(b"1 "):
            changed += 1
            staged += row[2:3] != b"."
    return dict(dirty=bool(changed or untracked or conflicted), changed=changed, staged=staged,
                untracked=untracked, conflicted=conflicted)


class GitProjects:
    def __init__(self, configured, host, public_labels=False):
        if not isinstance(configured, dict) or len(configured) > 32:
            raise ValueError("gitProjects must map at most 32 project IDs to absolute directories")
        self.roots = {}
        for project, value in configured.items():
            path = Path(value) if isinstance(value, str) else Path()
            if not path.is_absolute():
                raise ValueError("gitProjects requires absolute project directories")
            # The configured canonical target remains fixed for this Bridge run.
            self.roots[identifier(project)] = path.resolve()
        self.host = host
        self.public_labels = public_labels
        self.git = shutil.which("git")
        self.gate = threading.Lock()
        self.cache = {}

    def query(self, project):
        root = self.roots.get(project)
        if root is None:
            return None
        if not self.git or not self.gate.acquire(blocking=False):
            raise GitUnavailable()
        try:
            previous = self.cache.get(project)
            if previous and time.monotonic() - previous[0] < 20:
                return previous[1]
            result = self.scan(directory(root))
            self.cache[project] = time.monotonic(), result
            return result
        except (OSError, ValueError, RuntimeError) as exc:
            raise GitUnavailable() from exc
        finally:
            self.gate.release()

    def scan(self, root):
        gitdir, common = linked_metadata(root)
        objects = directory(common / "objects")
        if (objects / "info" / "alternates").exists() or (objects / "info" / "http-alternates").exists():
            raise GitUnavailable()
        with tempfile.TemporaryDirectory(prefix="dormpanel-git-") as name:
            scratch = Path(name)
            (scratch / "refs").mkdir()
            config = scratch / "config"
            base = ("[core]\nrepositoryformatversion = 0\nbare = false\nfsmonitor = false\n"
                    "untrackedCache = false\n")
            if os.name == "nt":
                base += "autocrlf = true\nfilemode = false\nsymlinks = false\nignorecase = true\n"
            config.write_text(base, encoding="ascii")
            head = metadata(gitdir / "HEAD", 4096)
            (scratch / "HEAD").write_bytes(head)
            index = metadata(gitdir / "index", INDEX_LIMIT, optional=True)
            if index is not None:
                (scratch / "index").write_bytes(index)
            packed = metadata(common / "packed-refs", REF_LIMIT, optional=True)
            if packed is not None:
                (scratch / "packed-refs").write_bytes(packed)
            coverage = ["GLOBAL_IGNORE_OMITTED", "SUBMODULES_OMITTED", "REPOSITORY_EXTENSIONS_ISOLATED"]
            excludes = common / "info" / "exclude"
            try:
                if excludes.resolve() != excludes:
                    raise GitUnavailable()
                ignored = metadata(excludes, IGNORE_LIMIT, optional=True)
                if ignored is not None:
                    (scratch / "info").mkdir()
                    (scratch / "info" / "exclude").write_bytes(ignored)
            except (GitUnavailable, OSError):
                coverage.append("LOCAL_EXCLUDE_UNAVAILABLE")
            branch = None
            if head.startswith(b"ref: refs/heads/"):
                ref = head[5:].decode("utf-8").strip()
                parts = ref.split("/")
                if any(part in ("", ".", "..") or "\\" in part or ":" in part for part in parts):
                    raise GitUnavailable()
                target = common.joinpath(*parts)
                if target.resolve() != target:
                    raise GitUnavailable()
                loose = metadata(target, 4096, optional=True)
                if loose is not None:
                    output = scratch.joinpath(*parts)
                    output.parent.mkdir(parents=True, exist_ok=True)
                    output.write_bytes(loose)
                if self.public_labels:
                    branch = display_text(ref.removeprefix("refs/heads/"), 96)
            budget = time.monotonic() + 3
            def git(*args, optional=False):
                return run(self.git, scratch, root, objects, budget, *args, optional=optional)

            if (common / "config").is_symlink():
                raise GitUnavailable()
            original = common / "config"
            if metadata(original, REF_LIMIT, optional=True) is None:
                raise GitUnavailable()
            extensions = git("config", "--file", str(original), "--no-includes", "--get-regexp",
                             r"^extensions\.(objectformat|refstorage|worktreeconfig)$", optional=True)
            if extensions:
                for line in extensions.lower().splitlines():
                    if line.startswith((b"extensions.objectformat ", b"extensions.refstorage ")) and line not in (
                            b"extensions.objectformat sha1", b"extensions.refstorage files"):
                        raise GitUnavailable()
            approved = git("config", "--file", str(common / "config"), "--no-includes", "--get-regexp",
                           r"^core\.(autocrlf|eol|filemode|ignorecase|symlinks)$", optional=True)
            if approved:
                allow = {b"autocrlf": {b"true", b"false", b"input"}, b"eol": {b"lf", b"crlf", b"native"}}
                booleans = {b"filemode", b"ignorecase", b"symlinks"}
                lines = []
                for line in approved.splitlines():
                    name, _, value = line.partition(b" ")
                    key = name.removeprefix(b"core.")
                    if value in allow.get(key, {b"true", b"false"} if key in booleans else set()):
                        lines.append(key.decode() + " = " + value.decode() + "\n")
                config.write_text(base + "".join(lines), encoding="ascii")

            commit = git("rev-parse", "--verify", "HEAD^{commit}", optional=True)
            if commit and (len(commit.strip()) != 40 or any(c not in b"0123456789abcdef" for c in commit.strip())):
                raise GitUnavailable()
            if commit is None and (not head.startswith(b"ref: refs/heads/") or
                                   git("rev-parse", "--verify", "HEAD", optional=True) is not None):
                raise GitUnavailable()
            if commit and index is None:
                raise GitUnavailable()
            result = summarize_status(git("status", "--porcelain=v2", "-z", "--no-renames",
                                          "--ignore-submodules=all", "--untracked-files=all"))
            result.update(version=1, checkedAt=clock(), branch=branch, head=commit.decode().strip()[:12] if commit else None,
                          repositoryId=stable(self.host, str(common)), worktreeId=stable(self.host, str(root)),
                          diffAvailable=False, verification="UNKNOWN", statusCoverage="PARTIAL", coverageGaps=coverage)
            try:
                # HEAD-to-worktree includes tracked staged and unstaged modifications.
                # No filenames or patch content leave the Bridge.
                if commit:
                    counts = git("diff", "--numstat", "-z", "--no-ext-diff", "--no-textconv", "--no-renames",
                                 "--ignore-submodules=all", "HEAD", "--")
                    inserted = deleted = binary = 0
                    for entry in counts.split(b"\0"):
                        if not entry:
                            continue
                        plus, minus, _ = entry.split(b"\t", 2)
                        if plus == b"-" and minus == b"-":
                            binary += 1
                        else:
                            inserted += int(plus)
                            deleted += int(minus)
                    result.update(diffAvailable=True, insertions=inserted, deletions=deleted, binary=binary)
            except (GitUnavailable, ValueError):
                pass
            return result
