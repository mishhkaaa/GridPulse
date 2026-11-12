#!/usr/bin/env bash
# Start shared infrastructure. Usage: scripts/infra-up.sh [infra|obs|all]   (default: infra)
# Requires a running Docker daemon and a .env file (cp .env.example .env).
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] || { echo "ERROR: .env missing. Run: cp .env.example .env" >&2; exit 1; }
MODE="${1:-infra}"
COMPOSE=(docker compose --env-file .env -f infrastructure/docker/docker-compose.yml)
case "$MODE" in
  infra) "${COMPOSE[@]}" --profile infra up -d --wait ;;
  obs)   "${COMPOSE[@]}" --profile obs up -d ;;
  all)   "${COMPOSE[@]}" --profile infra --profile obs up -d ;;
  *) echo "usage: $0 [infra|obs|all]" >&2; exit 2 ;;
esac
"${COMPOSE[@]}" --profile infra --profile obs ps
