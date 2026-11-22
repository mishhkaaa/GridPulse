#!/usr/bin/env bash
# ISOLATED test environment: the full GridPulse stack as a separate Docker Compose PROJECT (default "gridpulse-iso") with its OWN volumes
# (gridpulse-iso_pgdata, _kafkadata, ...), its own PostgreSQL/Kafka/Redis, fresh migrations and deterministic fixtures. The development database
# (project "gridpulse", volumes gridpulse_*) is never touched by anything in this script.
#
#   bash scripts/iso-env.sh status                  what is running, which volumes exist
#   bash scripts/iso-env.sh pause-dev               NON-destructive: stop the host-process dev stack and the dev containers (volumes kept)
#   bash scripts/iso-env.sh resume-dev              start the dev containers again (then: bash scripts/stack-up.sh --fast --gateway)
#   bash scripts/iso-env.sh up [--build]            start the isolated stack (infra + 7 services + Eureka + gateway + frontend + observability)
#   bash scripts/iso-env.sh fixtures small|medium|high [--seed N]   deterministic fixtures (see tests/performance/load.py)
#   bash scripts/iso-env.sh assert-clean            verify migrations ran and no stale business rows/reservations/outbox exist
#   bash scripts/iso-env.sh down                    remove the isolated containers, KEEP its volumes
#   GRIDPULSE_ALLOW_TEST_RESET=1 bash scripts/iso-env.sh reset --confirm gridpulse-iso
#                                                   DELETE the isolated environment's volumes (only that project's), re-create it, re-run migrations
#
# Every test tool in this repository targets a stack through GRIDPULSE_PROJECT (container names <project>-postgres-1 etc.); export it before running them:
#   export GRIDPULSE_PROJECT=gridpulse-iso
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$PATH:/c/Users/mishk/AppData/Local/Programs/DockerDesktop/resources/bin"
PROJECT="${GRIDPULSE_PROJECT:-gridpulse-iso}"
DEV_PROJECT=gridpulse
[ -f .env ] || { echo "ERROR: .env missing" >&2; exit 1; }

# ---- guard: this script may only ever operate on an isolated test project
if ! [[ "$PROJECT" =~ ^gridpulse-iso(-[a-z0-9]+)*$ ]]; then
  echo "REFUSING: project '$PROJECT' is not an isolated test project (must match gridpulse-iso[-name]). The development project is never managed here." >&2; exit 3
fi
C=(docker compose -p "$PROJECT" --env-file .env -f infrastructure/docker/docker-compose.yml --profile infra --profile apps --profile edge --profile obs)
export EUREKA_ENABLED=true PROMETHEUS_CONFIG=../observability/prometheus/prometheus.compose.yml

volumes() { docker volume ls --filter "label=com.docker.compose.project=$1" --format '{{.Name}}'; }

dev_in_the_way() {
  local busy=0
  if [ -n "$(docker ps -q --filter "label=com.docker.compose.project=$DEV_PROJECT")" ]; then echo "  dev containers (project $DEV_PROJECT) are running"; busy=1; fi
  # host-process services only matter while the isolated project is NOT itself the one publishing these ports
  if [ -z "$(docker ps -q --filter "label=com.docker.compose.project=$PROJECT")" ]; then
    for p in 8080 8081 8083 8085 8761; do curl -sf -m 2 "http://localhost:$p/actuator/health" >/dev/null 2>&1 && { echo "  a host-process service answers on :$p"; busy=1; }; done
  fi
  return $busy
}

case "${1:-}" in
  status)
    echo "isolated project: $PROJECT"; docker ps --filter "label=com.docker.compose.project=$PROJECT" --format '  {{.Names}}  {{.Status}}'
    echo "isolated volumes:"; volumes "$PROJECT" | sed 's/^/  /'
    echo "dev volumes (untouched by this script):"; volumes "$DEV_PROJECT" | sed 's/^/  /' ;;
  pause-dev)
    bash scripts/stack-down.sh 2>&1 | tail -1
    ids=$(docker ps -q --filter "label=com.docker.compose.project=$DEV_PROJECT")
    [ -n "$ids" ] && docker stop $ids >/dev/null && echo "stopped dev containers (not removed; volumes kept)"
    echo "dev volumes still present:"; volumes "$DEV_PROJECT" | sed 's/^/  /' ;;
  resume-dev)
    ids=$(docker ps -aq --filter "label=com.docker.compose.project=$DEV_PROJECT")
    [ -n "$ids" ] && docker start $ids >/dev/null && echo "dev containers started" ;;
  up)
    shift; FLAGS=(-d); [ "${1:-}" = "--build" ] && { FLAGS+=(--build); ./mvnw -q -B -DskipTests package; }
    if ! dev_in_the_way; then echo "ERROR: the development stack occupies the ports/memory. Run: bash scripts/iso-env.sh pause-dev" >&2; exit 1; fi
    "${C[@]}" up "${FLAGS[@]}" ;;
  fixtures)
    shift; PRESET="${1:?preset small|medium|high}"; shift || true
    GRIDPULSE_PROJECT="$PROJECT" python tests/performance/load.py fixture --preset "$PRESET" "$@" ;;
  assert-clean)
    GRIDPULSE_PROJECT="$PROJECT" python tests/performance/env_check.py --expect clean ;;
  down)
    "${C[@]}" down --remove-orphans ;;                                   # NO -v
  reset)
    shift
    [ "${GRIDPULSE_ALLOW_TEST_RESET:-}" = "1" ] || { echo "REFUSING: set GRIDPULSE_ALLOW_TEST_RESET=1 to allow deleting the ISOLATED test environment's data." >&2; exit 3; }
    [ "${1:-}" = "--confirm" ] && [ "${2:-}" = "$PROJECT" ] || { echo "REFUSING: pass  --confirm $PROJECT  (typing the project name confirms the deletion)." >&2; exit 3; }
    echo "About to delete ONLY these volumes of the isolated project '$PROJECT':"; volumes "$PROJECT" | sed 's/^/  /'
    echo "Development volumes that will NOT be touched:"; volumes "$DEV_PROJECT" | sed 's/^/  /'
    "${C[@]}" down -v --remove-orphans                                   # scoped to -p $PROJECT; no prune, no other project
    echo "isolated environment deleted; re-create with:  bash scripts/iso-env.sh up" ;;
  *) sed -n '2,22p' "$0"; exit 2 ;;
esac
