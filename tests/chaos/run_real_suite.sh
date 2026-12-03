#!/usr/bin/env bash
# Runs the whole chaos suite against the REAL seven-service stack, one scenario after the other, and saves one log per scenario.
#   bash scripts/infra-up.sh && bash scripts/stack-up.sh --fast --gateway     # stack must be up first
#   bash tests/chaos/run_real_suite.sh [scenario ...]                         # default: all
# Destructive (kills OUR service processes, pauses OUR Kafka container); safety model: see tests/chaos/chaos.py. Isolated local stack only.
# Results: tests/chaos/results/<UTC>-<scenario>.json (copy the ones you want to keep to docs/progress/evidence/chaos/), logs .run/logs/chaos-<scenario>.log
cd "$(dirname "$0")/../.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
ALL=(grid-kill allocation-kill session-kill burst-restart station-kill metering-kill incident-kill kafka-pause duplicate-delivery out-of-order consumer-resume)
SCEN=("$@"); [ ${#SCEN[@]} -eq 0 ] && SCEN=("${ALL[@]}")
mkdir -p .run/logs
for s in "${SCEN[@]}"; do
  flags=(--p1-real --confirm-destructive)
  [ "$s" = kafka-pause ] && flags+=(--allow-infra)
  bash scripts/stack-up.sh --fast --gateway > ".run/logs/chaos-pre-$s.log" 2>&1 || { echo "stack not healthy before $s - stopping" >&2; exit 1; }
  sleep 20
  echo "=== $s ($(date -u +%H:%M:%SZ))"
  python tests/chaos/chaos.py run "$s" "${flags[@]}" > ".run/logs/chaos-$s.log" 2>&1
  echo "    exit $? : $(tail -1 ".run/logs/chaos-$s.log" | cut -c1-200)"
done
echo "suite finished $(date -u +%H:%M:%SZ)"
