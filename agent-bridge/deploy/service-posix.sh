#!/bin/sh
set -eu
umask 077
cli="${XDG_BIN_HOME:-$HOME/.local/bin}/dormpanel-agent"
case ${1:-} in install|start|stop|restart|status|logs|uninstall) action=$1 ;; *)
    echo '用法: service-posix.sh install|start|stop|restart|status|logs|uninstall' >&2
    exit 2;;
esac
case $(uname -s) in
    Linux)
        unit=dormpanel-agent.service
        directory="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
        case "$action" in
            install)
                test -x "$cli"
                mkdir -p "$directory"
                python3 - "$cli" "$directory/$unit" <<'PY'
import json
from pathlib import Path
import sys
cli, path = sys.argv[1:]
cli = json.dumps(cli.replace("%", "%%"), ensure_ascii=False)
Path(path).write_text(
    "[Unit]\nDescription=DormPanel Agent Bridge\n"
    "[Service]\nType=simple\nUMask=0077\nRestart=on-failure\nRestartSec=5\n"
    f"ExecStart={cli} serve\n[Install]\nWantedBy=default.target\n"
)
PY
                systemctl --user daemon-reload
                systemctl --user enable "$unit"
                ;;
            uninstall)
                systemctl --user disable --now "$unit"
                rm -f -- "$directory/$unit"
                systemctl --user daemon-reload
                ;;
            logs) journalctl --user -u "$unit" --no-pager -n 100 ;;
            *) systemctl --user "$action" "$unit" ;;
        esac
        ;;
    Darwin)
        label=io.dormpanel.agent
        domain="gui/$(id -u)"
        service="$domain/$label"
        file="$HOME/Library/LaunchAgents/$label.plist"
        logs="${XDG_DATA_HOME:-$HOME/.local/share}/dormpanel-agent/logs"
        case "$action" in
            install)
                test -x "$cli"
                mkdir -p "$(dirname "$file")" "$logs"
                python3 - "$file" "$cli" "$label" "$logs" <<'PY'
import plistlib
from pathlib import Path
import sys
file, cli, label, logs = sys.argv[1:]
with Path(file).open("wb") as output:
    plistlib.dump({
        "Label": label, "ProgramArguments": [cli, "serve"], "RunAtLoad": True,
        "KeepAlive": {"SuccessfulExit": False},
        "StandardOutPath": logs + "/bridge.log", "StandardErrorPath": logs + "/bridge-error.log",
    }, output)
PY
                if ! launchctl print "$service" >/dev/null 2>&1; then launchctl bootstrap "$domain" "$file"; fi
                ;;
            start) launchctl bootstrap "$domain" "$file" ;;
            stop) launchctl bootout "$service" ;;
            restart)
                if launchctl print "$service" >/dev/null 2>&1; then launchctl bootout "$service"; fi
                launchctl bootstrap "$domain" "$file"
                ;;
            status) launchctl print "$service" ;;
            logs) tail -n 100 "$logs/bridge.log" "$logs/bridge-error.log" ;;
            uninstall)
                if launchctl print "$service" >/dev/null 2>&1; then launchctl bootout "$service"; fi
                rm -f -- "$file"
                ;;
        esac
        ;;
    *) echo '需要 Linux 或 macOS' >&2; exit 1;;
esac
