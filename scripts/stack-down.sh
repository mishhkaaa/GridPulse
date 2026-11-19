#!/usr/bin/env bash
# Stops the processes started by stack-up.sh / p2-up.sh (recorded pids + exact command-line match of OUR jars and stub; never by port).
cd "$(dirname "$0")/.."
for f in .run/pids/*.pid; do [ -e "$f" ] || break; kill "$(cat "$f")" 2>/dev/null && echo "stopped $(basename "$f" .pid)"; rm -f "$f"; done
powershell -NoProfile -ExecutionPolicy Bypass -File "$(cygpath -w scripts/p2-kill-orphans.ps1)"
echo done.
