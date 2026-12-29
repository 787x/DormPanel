"""Select CI suites from both sides of renames, or an explicit dispatch."""
import os
import subprocess

ALL = set("android fnos sync_server bridge ha sync room panel phone security".split())
SYNC = {"sync", "android", "fnos", "sync_server", "room"}


def is_document(path):
    name = path.rsplit("/", 1)[-1].lower()
    return (path.startswith("docs/") or name.endswith((".md", ".rst", ".mdx"))
            or name in {"readme", "readme.txt", "license", "license.txt"})


def select(paths):
    jobs = set()
    for path in paths:
        root = path.split("/")[0]
        if is_document(path):
            continue
        jobs.add("security")
        if root in ("app", "phone-app"):
            jobs.update(("android", "panel" if root == "app" else "phone"))
            if any(x in path.lower() for x in ("sync", "schedule", "database", "migration", "webdav")):
                jobs.update(SYNC)
        elif root in ("schedule-core", "test-vectors") or path.startswith("tools/sync_"):
            jobs.update(SYNC)
            jobs.update(("phone", "panel"))
            if root == "test-vectors":
                jobs.add("bridge")
        elif root == "agent-core":
            jobs.update(("android", "bridge", "panel", "phone"))
        elif root == "fnos-app":
            jobs.add("fnos")
            if not path.startswith(("fnos-app/web/", "fnos-app/browser-test/")):
                jobs.update(SYNC)
        elif root == "sync-server":
            jobs.add("sync_server")
        elif root == "homeassistant":
            jobs.add("ha")
        elif root == "agent-bridge":
            jobs.update(("bridge", "android"))
        elif root == "agent-bridge-rs":
            jobs.add("bridge")
        else:
            return ALL
    return jobs


def plan():
    mode = os.environ["MODE"]
    if mode == "all":
        return ALL
    if mode == "sync":
        return SYNC
    if mode in ALL:
        return {mode}
    if mode not in ("changes", "main"):
        raise ValueError(mode)
    base, head = os.environ["BASE"], os.environ["HEAD"]
    main = mode == "main"
    if main and (not base or base == "0" * 40):
        return ALL
    # Push events compare endpoint trees, including every commit in the push.
    revision = base + (".." if main else "...") + head
    try:
        diff = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", revision])
    except subprocess.CalledProcessError:
        if main:  # A force push can leave the previous commit unreachable.
            return ALL
        raise
    paths = os.fsdecode(diff).split("\0")[:-1]
    if main:
        return set() if paths and all(map(is_document, paths)) else ALL
    return select(paths)


if __name__ == "__main__":
    selected = plan()
    for name in sorted(ALL):
        print(f"{name}={str(name in selected).lower()}")
