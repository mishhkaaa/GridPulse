#!/usr/bin/env bash
# Starts Person 2's four services (+ optionally the Person 1 STUBS) as local processes against the shared infrastructure.
#   scripts/p2-up.sh [--build] [--no-stubs] [--fast]
#     --build     (re)build the jars first (./mvnw -DskipTests package)
#     --no-stubs  do not start tests/stubs/p1_stubs.py (use when the real Person 1 services run)
#     --fast      short timeouts for smoke tests: heartbeat timeout 6 s, progress interval 500 ms, reconciliation every 15 s
# Logs: .run/logs/<service>.log   PIDs: .run/pids/<service>.pid   Stop with scripts/p2-down.sh
# Prerequisite: scripts/infra-up.sh has been run (PostgreSQL, Redis, Kafka + topics).
set -euo pipefail
cd "$(dirname "$0")/.."
BUILD=0; STUBS=1; FAST=0
for a in "$@"; do case "$a" in --build) BUILD=1;; --no-stubs) STUBS=0;; --fast) FAST=1;; *) echo "unknown option $a" >&2; exit 2;; esac; done
[ -f .env ] || { echo "ERROR: .env missing (cp .env.example .env)" >&2; exit 1; }
set -a; . ./.env; set +a
export REDIS_PORT="${REDIS_PORT:-6379}" POSTGRES_PORT="${POSTGRES_PORT:-5432}" GP_DB_PASSWORD="${GP_DB_PASSWORD:?}"
if [ "$FAST" = 1 ]; then
  export HEARTBEAT_TIMEOUT_SEC=6 PROGRESS_MIN_INTERVAL_MS=500 RECONCILIATION_INTERVAL_MS=15000 TELEMETRY_SILENT_AFTER_SEC=45
fi

SERVICES=(vehicle-service:8081 station-service:8082 metering-service:8086 incident-recovery-service:8087)
mkdir -p .run/logs .run/pids
if [ "$BUILD" = 1 ] || ! ls services/vehicle-service/target/*.jar >/dev/null 2>&1; then
  # Windows keeps a jar locked while a service runs from it, so a rebuild must stop our processes first.
  bash scripts/p2-down.sh >/dev/null 2>&1 || true
  echo "building..."; ./mvnw -q -B -DskipTests -pl libs/gridpulse-test-support,libs/gridpulse-platform,services/vehicle-service,services/station-service,services/metering-service,services/incident-recovery-service install
fi

for sp in "${SERVICES[@]}"; do
  svc="${sp%%:*}"; port="${sp##*:}"
  if curl -sf "http://localhost:$port/actuator/health" >/dev/null 2>&1; then echo "$svc already running on :$port"; continue; fi
  jar=$(ls services/$svc/target/$svc-*.jar | grep -v original | head -1)
  # Incident & Recovery reconciles against Grid/Session/Station: point at the stubs (same default ports as the real services).
  nohup java -Xmx384m -jar "$jar" --server.port="$port" > ".run/logs/$svc.log" 2>&1 &
  echo $! > ".run/pids/$svc.pid"
  echo "started $svc on :$port (pid $(cat .run/pids/$svc.pid))"
done

if [ "$STUBS" = 1 ]; then
  if curl -sf "http://localhost:8085/api/v1/sessions" >/dev/null 2>&1; then echo "something already listens on :8085, not starting stubs";
  else
    nohup python tests/stubs/p1_stubs.py --kafka "localhost:${KAFKA_PORT:-9092}" --station-url http://localhost:8082 > .run/logs/p1-stubs.log 2>&1 &
    echo $! > .run/pids/p1-stubs.pid; echo "started P1 STUBS on :8083/:8085 (pid $(cat .run/pids/p1-stubs.pid))"
  fi
fi

echo "waiting for health..."
for sp in "${SERVICES[@]}"; do
  svc="${sp%%:*}"; port="${sp##*:}"
  for i in $(seq 1 90); do
    curl -sf "http://localhost:$port/actuator/health" | grep -q '"UP"' && { echo "  $svc UP"; break; }
    [ "$i" = 90 ] && { echo "  $svc did NOT become healthy; see .run/logs/$svc.log" >&2; exit 1; }
    sleep 2
  done
done
echo "ready."
