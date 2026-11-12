#!/usr/bin/env bash
# Stop shared infrastructure. Usage: scripts/infra-down.sh [--volumes]
#   --volumes  also DELETES all data (PostgreSQL, Kafka, Prometheus, Tempo, Grafana). Ask your teammate first if shared.
set -euo pipefail
cd "$(dirname "$0")/.."
ARGS=()
if [ "${1:-}" = "--volumes" ]; then ARGS+=(--volumes); echo "WARNING: removing volumes (all local data)"; fi
docker compose --env-file .env -f infrastructure/docker/docker-compose.yml --profile infra --profile obs down "${ARGS[@]}"
