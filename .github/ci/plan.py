"""Select CI suites from both sides of renames, or an explicit dispatch."""
import os
import subprocess

ALL = set("android fnos bridge ha sync room panel phone security".split())
SYNC = {"sync", "android", "fnos", "room"}


def select(paths):
    jobs = set()
    for path in paths:
        root = path.split("/")[0]
        if root in ("docs", "LICENSE") or ("/" not in path and path.endswith(".md")):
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
        elif root == "homeassistant":
            jobs.add("ha")
        elif root == "agent-bridge":
            jobs.update(("bridge", "android"))
        else:
            return ALL
    return jobs


def plan():
    mode = os.environ["MODE"]
    if mode == "main":
        return {"sync"}
    if mode == "all":
        return ALL
    if mode == "sync":
        return SYNC
    if mode in ALL:
        return {mode}
    if mode != "changes":
        raise ValueError(mode)
    diff = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z",
                                    os.environ["BASE"] + "..." + os.environ["HEAD"]])
    return select(os.fsdecode(diff).split("\0")[:-1])


if __name__ == "__main__":
    selected = plan()
    for name in sorted(ALL):
        print(f"{name}={str(name in selected).lower()}")
