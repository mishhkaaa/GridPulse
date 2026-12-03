#!/usr/bin/env bash
# Reproducible benchmark suite on the ISOLATED stack (scripts/iso-env.sh). Same fixture, same parameters, N repetitions, sessions cancelled between runs.
#   bash scripts/iso-env.sh pause-dev && bash scripts/iso-env.sh up        # once
#   bash tests/performance/run_benchmarks.sh [reps]                         # fixture (seed 21, preset high) + load + spike + stress
# Output: tests/performance/results/<kind>-<UTC>/ (summary.json, steps.csv, samples.csv, PNGs); logs .run/logs/bench-*.log
cd "$(dirname "$0")/../.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
export GRIDPULSE_PROJECT=gridpulse-iso
REPS="${1:-3}"
mkdir -p .run/logs
L=tests/performance/load.py
echo "== fixture ($(date -u +%H:%M:%SZ))"; python $L fixture --preset high --seed 21 > .run/logs/bench-fixture.log 2>&1 || { echo "fixture failed"; exit 1; }
tail -1 .run/logs/bench-fixture.log
settle() { python $L cleanup > ".run/logs/bench-cleanup-$1.log" 2>&1; sleep 45; }
for r in $(seq 1 "$REPS"); do
  echo "== load rep $r ($(date -u +%H:%M:%SZ))";  python $L load --steps 5,10,20,30,40 --step-sec 25 --warmup-sec 15 --label "rep$r" > ".run/logs/bench-load-$r.log" 2>&1; settle "load$r"
  echo "== spike rep $r ($(date -u +%H:%M:%SZ))"; python $L spike --base 5 --peak 25 --base-sec 30 --peak-sec 20 --recover-sec 60 --warmup-sec 15 --label "rep$r" > ".run/logs/bench-spike-$r.log" 2>&1; settle "spike$r"
done
echo "== stress ($(date -u +%H:%M:%SZ))"; python $L stress --start 10 --step 10 --max-rate 60 --step-sec 10 --slo-p95-ms 1000 --warmup-sec 15 --label "rep1" > .run/logs/bench-stress.log 2>&1; settle stress
echo "benchmarks finished $(date -u +%H:%M:%SZ)"
