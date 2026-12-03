#!/usr/bin/env bash
# Rubric smoke test on Minikube: deployment, database-per-service, security at the gateway, sync+async communication.
#   bash scripts/k8s-smoke.sh [deployment|database|security|communication|all]
cd "$(dirname "$0")/.." || exit 1
export PATH="$PATH:$HOME/scoop/shims:$HOME/AppData/Local/Programs/DockerDesktop/resources/bin"
exec python tests/k8s/smoke.py "${1:-all}"
