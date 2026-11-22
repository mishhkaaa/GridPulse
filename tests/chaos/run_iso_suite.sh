#!/usr/bin/env bash
# Chaos scenarios against the ISOLATED containerised stack (scripts/iso-env.sh), N repetitions each, one log per run.
#   bash tests/chaos/run_iso_suite.sh <reps> <scenario> [scenario ...]
# Faults are `docker kill` / `docker start` of exactly gridpulse-iso-<service>-1. Results: tests/chaos/results/*.json, logs .run/logs/chaosiso-<scenario>-<n>.log
cd "$(dirname "$0")/../.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
export GRIDPULSE_PROJECT=gridpulse-iso GRIDPULSE_RUNTIME=compose
REPS="${1:?reps}"; shift
mkdir -p .run/logs
for s in "$@"; do
  for n in $(seq 1 "$REPS"); do
    flags=(--p1-real --confirm-destructive); [ "$s" = kafka-pause ] && flags+=(--allow-infra)
    echo "=== $s run $n ($(date -u +%H:%M:%SZ))"
    python tests/chaos/chaos.py run "$s" "${flags[@]}" > ".run/logs/chaosiso-$s-$n.log" 2>&1
    echo "    exit $? : $(tail -1 ".run/logs/chaosiso-$s-$n.log" | cut -c1-200)"
    sleep 20
  done
done
echo "suite finished $(date -u +%H:%M:%SZ)"
