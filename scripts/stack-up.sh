#!/usr/bin/env bash
# Starts ALL SEVEN real business services as local processes (NO Person 1 stubs) against the shared infrastructure.
#   scripts/stack-up.sh [--build] [--fast]
#     --build  stop our processes, then ./mvnw -DskipTests package for all seven modules
#     --fast   short timers for smoke runs (heartbeat timeout 6 s, progress interval 500 ms, reconciliation 15 s)
# Logs .run/logs/<svc>.log, pids .run/pids/<svc>.pid. Stop with scripts/stack-down.sh. Prerequisite: scripts/infra-up.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
BUILD=0; FAST=0
for a in "$@"; do case "$a" in --build) BUILD=1;; --fast) FAST=1;; *) echo "unknown option $a" >&2; exit 2;; esac; done
[ -f .env ] || { echo "ERROR: .env missing" >&2; exit 1; }
set -a; . ./.env; set +a
export POSTGRES_HOST=localhost POSTGRES_PORT="${POSTGRES_PORT:-5432}" REDIS_PORT="${REDIS_PORT:-6379}" GP_DB_PASSWORD="${GP_DB_PASSWORD:?}"
export KAFKA_BOOTSTRAP="localhost:${KAFKA_PORT:-9092}" KAFKA_BOOTSTRAP_SERVERS="localhost:${KAFKA_PORT:-9092}" EUREKA_ENABLED=false
export GRID_SERVICE_URL=http://localhost:8083 STATION_SERVICE_URL=http://localhost:8082 SESSION_SERVICE_URL=http://localhost:8085
export GRID_URL=http://localhost:8083 SESSION_URL=http://localhost:8085 STATION_URL=http://localhost:8082
[ "$FAST" = 1 ] && export HEARTBEAT_TIMEOUT_SEC=6 PROGRESS_MIN_INTERVAL_MS=500 RECONCILIATION_INTERVAL_MS=15000 TELEMETRY_SILENT_AFTER_SEC=45
SERVICES=(vehicle-service:8081 station-service:8082 grid-capacity-service:8083 allocation-service:8084 charging-session-service:8085 metering-service:8086 incident-recovery-service:8087)
mkdir -p .run/logs .run/pids
if [ "$BUILD" = 1 ] || ! ls services/vehicle-service/target/*-SNAPSHOT.jar >/dev/null 2>&1; then
  bash scripts/stack-down.sh >/dev/null 2>&1 || true
  echo "building all seven modules..."; ./mvnw -q -B -DskipTests package
fi
for sp in "${SERVICES[@]}"; do
  svc="${sp%%:*}"; port="${sp##*:}"
  if curl -sf "http://localhost:$port/actuator/health" >/dev/null 2>&1; then echo "$svc already running on :$port"; continue; fi
  jar=$(ls services/$svc/target/$svc-*-SNAPSHOT.jar | head -1)
  nohup java -Xmx384m -jar "$jar" --server.port="$port" > ".run/logs/$svc.log" 2>&1 &
  echo $! > ".run/pids/$svc.pid"; echo "started $svc :$port"
done
echo "waiting for health..."; bad=0
for sp in "${SERVICES[@]}"; do
  svc="${sp%%:*}"; port="${sp##*:}"
  for i in $(seq 1 90); do
    curl -sf "http://localhost:$port/actuator/health" | grep -q '"UP"' && { echo "  UP   $svc"; break; }
    [ "$i" = 90 ] && { echo "  DOWN $svc (see .run/logs/$svc.log)" >&2; bad=1; }
    sleep 2
  done
done
[ "$bad" = 0 ] && echo "all seven services healthy" || exit 1
