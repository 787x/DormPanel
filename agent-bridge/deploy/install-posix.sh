#!/bin/sh
# Install into a new environment and switch the CLI only after verification.
set -eu
umask 077
case $(uname -s) in Linux|Darwin) ;; *) echo '需要 Linux 或 macOS' >&2; exit 1;; esac
if [ "$#" -ne 2 ]; then
    echo '用法: install-posix.sh <Bridge wheel> <requirements.lock>' >&2
    exit 2
fi
wheel=$1
requirement_lock=$2
prefix="${XDG_DATA_HOME:-$HOME/.local/share}/dormpanel-agent"
bin="${XDG_BIN_HOME:-$HOME/.local/bin}"
mkdir -p "$prefix" "$bin"
if [ -e "$bin/dormpanel-agent" ] && [ ! -L "$bin/dormpanel-agent" ]; then
    echo '目标位置已有入口，请先确认归属' >&2
    exit 1
fi
if [ -L "$bin/dormpanel-agent" ]; then
    case $(readlink "$bin/dormpanel-agent") in "$prefix"/runtime.*/bin/dormpanel-agent) ;; *)
        echo '目标位置已有其他入口，请先确认归属' >&2; exit 1;; esac
fi
env_dir=$(mktemp -d "$prefix/runtime.XXXXXXXX")
python=${DORMPANEL_BRIDGE_PYTHON:-python3}
"$python" -c 'import sys; assert sys.version_info >= (3,11), "Python 3.11+ required"'
if [ -n "${DORMPANEL_BRIDGE_UV:-}" ]; then
    "$DORMPANEL_BRIDGE_UV" venv --python "$python" "$env_dir"
    "$DORMPANEL_BRIDGE_UV" pip install --python "$env_dir/bin/python" --require-hashes -r "$requirement_lock"
    "$DORMPANEL_BRIDGE_UV" pip install --python "$env_dir/bin/python" --no-deps "$wheel"
else
    "$python" -m venv "$env_dir"
    "$env_dir/bin/python" -m pip install --require-hashes -r "$requirement_lock"
    "$env_dir/bin/python" -m pip install --no-deps "$wheel"
fi
"$env_dir/bin/dormpanel-agent" --version
"$env_dir/bin/python" - "$env_dir/bin/dormpanel-agent" "$bin/dormpanel-agent" <<'PY'
import os
import sys
from pathlib import Path
from uuid import uuid4
source, destination = sys.argv[1:]
temporary = Path(destination).with_suffix("." + uuid4().hex + ".tmp")
temporary.symlink_to(source)
try:
    os.replace(temporary, destination)
finally:
    temporary.unlink(missing_ok=True)
PY
printf '%s\n' "$bin/dormpanel-agent"
