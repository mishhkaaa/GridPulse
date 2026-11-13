#!/usr/bin/env bash
# Stops the processes started by scripts/p2-up.sh. Safe by construction: it only ever touches
#   (1) PIDs recorded in .run/pids, and
#   (2) processes whose COMMAND LINE matches exactly our artefacts (the four service jars, tests/stubs/p1_stubs.py).
# It never kills by port and never touches anything else. (On Windows the Python launcher spawns a child, so (1) alone leaves orphans.)
cd "$(dirname "$0")/.."
for f in .run/pids/*.pid; do
  [ -e "$f" ] || break
  name=$(basename "$f" .pid); pid=$(cat "$f")
  kill "$pid" 2>/dev/null && echo "stopped $name ($pid)"
  rm -f "$f"
done
if command -v powershell >/dev/null 2>&1; then
  powershell -NoProfile -ExecutionPolicy Bypass -File "$(cygpath -w scripts/p2-kill-orphans.ps1 2>/dev/null || echo scripts/p2-kill-orphans.ps1)"
else
  pkill -f 'p1_stubs\.py|(vehicle|station|metering|incident-recovery)-service-[0-9.]+(-SNAPSHOT)?\.jar' 2>/dev/null || true
fi
echo "done."
