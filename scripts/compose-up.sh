#!/usr/bin/env bash
# Docker Compose launcher for the containerised stack. (The host-process alternative used for development/tests is scripts/stack-up.sh.)
#
#   bash scripts/compose-up.sh infra          PostgreSQL, Redis, Kafka (+ topic init)
#   bash scripts/compose-up.sh obs            Prometheus, Tempo, Grafana (scrapes the compose network)
#   bash scripts/compose-up.sh apps           the seven business services (needs infra; build jars first or pass --build)
#   bash scripts/compose-up.sh edge           Eureka, API gateway, React frontend
#   bash scripts/compose-up.sh test           test stack = infra + apps, NO observability, NO edge (services registered nowhere, called by URL)
#   bash scripts/compose-up.sh full           everything: infra + apps + edge + obs, Eureka registration ON
#   bash scripts/compose-up.sh ps | logs <svc> | stop | down
#
#   --build   run ./mvnw -DskipTests package first (the images copy the jars) and rebuild images
#
# SAFE SHUTDOWN: `stop` pauses containers, `down` removes containers and the network. Neither ever removes volumes (databases, Kafka, Grafana keep their data);
# deleting data needs an explicit, manual `docker compose ... down -v` that this script deliberately does not offer.
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
[ -f .env ] || { echo "ERROR: .env missing. Run: cp .env.example .env" >&2; exit 1; }
MODE="${1:-}"; shift || true
BUILD=0; REST=()
for a in "$@"; do case "$a" in --build) BUILD=1;; *) REST+=("$a");; esac; done
C=(docker compose --env-file .env -f infrastructure/docker/docker-compose.yml)

need_jars() {
  if [ "$BUILD" = 1 ] || ! ls services/vehicle-service/target/*-SNAPSHOT.jar infrastructure/api-gateway/target/*-SNAPSHOT.jar >/dev/null 2>&1; then
    echo "building jars with the Maven wrapper..."; ./mvnw -q -B -DskipTests package
  fi
}
refuse_if_host_stack_runs() {
  for p in 8081 8083 8085 8080; do
    if curl -sf -m 2 "http://localhost:$p/actuator/health" >/dev/null 2>&1 || curl -sf -m 2 "http://localhost:8090/actuator/health" >/dev/null 2>&1; then
      echo "ERROR: a host-process stack is already answering on :$p. Run 'bash scripts/stack-down.sh' first (ports 8080-8087 would clash)." >&2; exit 1
    fi
  done
}
UPFLAGS=(-d); [ "$BUILD" = 1 ] && UPFLAGS+=(--build)

case "$MODE" in
  infra) "${C[@]}" --profile infra up -d --wait ;;
  obs)   PROMETHEUS_CONFIG=../observability/prometheus/prometheus.compose.yml "${C[@]}" --profile obs up "${UPFLAGS[@]}" ;;
  apps)  refuse_if_host_stack_runs; need_jars; "${C[@]}" --profile infra --profile apps up "${UPFLAGS[@]}" ;;
  edge)  refuse_if_host_stack_runs; need_jars; EUREKA_ENABLED=true "${C[@]}" --profile infra --profile apps --profile edge up "${UPFLAGS[@]}" ;;
  test)  refuse_if_host_stack_runs; need_jars; "${C[@]}" --profile infra --profile apps up "${UPFLAGS[@]}" ;;
  full)  refuse_if_host_stack_runs; need_jars
         EUREKA_ENABLED=true PROMETHEUS_CONFIG=../observability/prometheus/prometheus.compose.yml "${C[@]}" --profile infra --profile apps --profile edge --profile obs up "${UPFLAGS[@]}"
         echo; echo "UI http://localhost:${FRONTEND_PORT:-5173}   gateway http://localhost:8080   Eureka http://localhost:8761   Grafana http://localhost:${GRAFANA_PORT:-3000}" ;;
  ps)    "${C[@]}" --profile infra --profile apps --profile edge --profile obs ps ;;
  logs)  "${C[@]}" --profile infra --profile apps --profile edge --profile obs logs --tail 100 "${REST[@]}" ;;
  stop)  "${C[@]}" --profile infra --profile apps --profile edge --profile obs stop ;;
  down)  "${C[@]}" --profile infra --profile apps --profile edge --profile obs down --remove-orphans ;;   # NO -v: volumes are kept
  *) sed -n '2,19p' "$0"; exit 2 ;;
esac
