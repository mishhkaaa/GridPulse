#!/usr/bin/env bash
# Starts Minikube (Docker driver) and deploys GridPulse into the `gridpulse` namespace.
#   bash scripts/k8s-up.sh [--build] [--obs] [--no-stop-compose]
#     --build           (re)build the jars that are missing/stale are NOT rebuilt here; this builds the container images inside Minikube's Docker daemon
#     --obs             also deploy the optional observability overlay (Prometheus, Tempo, Grafana)
#     --no-stop-compose do not stop running GridPulse Compose stacks (the cluster needs the memory; use only if you know you have it)
# Compose stacks are only STOPPED (docker stop), never removed; their volumes are untouched.
# Requires: docker (Docker Desktop running), minikube, kubectl on PATH (scoop shims and Docker Desktop's bin are added below), and .env (see .env.example).
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$PATH:$HOME/scoop/shims:$HOME/AppData/Local/Programs/DockerDesktop/resources/bin"
NS=gridpulse; BUILD=0; OBS=0; STOP_COMPOSE=1
for a in "$@"; do case "$a" in --build) BUILD=1;; --obs) OBS=1;; --no-stop-compose) STOP_COMPOSE=0;; *) echo "unknown option $a" >&2; exit 2;; esac; done
MK_CPUS="${MK_CPUS:-6}"; MK_MEMORY="${MK_MEMORY:-6144}"; MK_DISK="${MK_DISK:-20g}"

for c in docker minikube kubectl; do command -v $c >/dev/null || { echo "ERROR: $c not found on PATH (install minikube with: scoop install minikube)" >&2; exit 1; }; done
docker info >/dev/null 2>&1 || { echo "ERROR: the Docker daemon is not running (start Docker Desktop)" >&2; exit 1; }
[ -f .env ] || { echo "ERROR: .env missing (cp .env.example .env and set the values)" >&2; exit 1; }
set -a; . ./.env; set +a
for v in POSTGRES_ADMIN_PASSWORD GP_DB_PASSWORD GRIDPULSE_JWT_SECRET GRIDPULSE_ADMIN_PASSWORD GRIDPULSE_OPERATOR_PASSWORD GRAFANA_ADMIN_PASSWORD; do
  [ -n "${!v:-}" ] || { echo "ERROR: $v is empty in .env" >&2; exit 1; }
done
[ ${#GRIDPULSE_JWT_SECRET} -ge 32 ] || { echo "ERROR: GRIDPULSE_JWT_SECRET must be at least 32 characters" >&2; exit 1; }

if [ "$STOP_COMPOSE" = 1 ]; then
  running=$(docker ps --format '{{.Names}}' | grep -E '^gridpulse(-iso)?-' || true)
  if [ -n "$running" ]; then echo "== stopping Compose containers (not removing them):"; echo "$running" | tr '\n' ' '; echo; echo "$running" | xargs docker stop >/dev/null; fi
fi

if ! minikube status -p minikube >/dev/null 2>&1; then
  echo "== starting Minikube (docker driver, ${MK_CPUS} cpus, ${MK_MEMORY} MB)"
  minikube start --driver=docker --cpus="$MK_CPUS" --memory="$MK_MEMORY" --disk-size="$MK_DISK"
fi
kubectl config use-context minikube >/dev/null
kubectl wait --for=condition=Ready node --all --timeout=180s

# Minikube's node runs containerd (no Docker daemon): images are built with the host Docker and loaded into the node with `minikube image load`.
# (imagePullPolicy IfNotPresent; no registry.)
build_image() { # <name> <context>
  local img="gridpulse/$1:k8s"
  if [ "$BUILD" = 1 ] || ! docker image inspect "$img" >/dev/null 2>&1; then
    echo "== building $img"; docker build -q -t "$img" "$2" >/dev/null
  fi
  if [ "$BUILD" = 1 ] || ! minikube image ls 2>/dev/null | grep -q "gridpulse/$1:k8s"; then
    echo "== loading $img into minikube"; minikube image load "$img"
  fi
}
for s in vehicle-service station-service grid-capacity-service allocation-service charging-session-service metering-service incident-recovery-service; do build_image "$s" "services/$s"; done
build_image discovery-server infrastructure/discovery-server
build_image api-gateway infrastructure/api-gateway
build_image frontend frontend

kubectl apply -f infrastructure/kubernetes/base/namespace.yaml >/dev/null
# Secret from .env: values never touch a file or the repository.
kubectl -n $NS create secret generic gridpulse-secrets \
  --from-literal=POSTGRES_ADMIN_USER="${POSTGRES_ADMIN_USER:-postgres}" --from-literal=POSTGRES_ADMIN_PASSWORD="$POSTGRES_ADMIN_PASSWORD" \
  --from-literal=GP_DB_PASSWORD="$GP_DB_PASSWORD" --from-literal=GRIDPULSE_JWT_SECRET="$GRIDPULSE_JWT_SECRET" \
  --from-literal=GRIDPULSE_OPERATOR_PASSWORD="$GRIDPULSE_OPERATOR_PASSWORD" --from-literal=GRIDPULSE_ADMIN_PASSWORD="$GRIDPULSE_ADMIN_PASSWORD" \
  --from-literal=GRAFANA_ADMIN_PASSWORD="$GRAFANA_ADMIN_PASSWORD" --dry-run=client -o yaml | kubectl apply -f - >/dev/null

echo "== applying manifests"
kubectl kustomize --load-restrictor=LoadRestrictionsNone infrastructure/kubernetes/base | kubectl apply -f - >/dev/null
[ "$OBS" = 1 ] && kubectl kustomize --load-restrictor=LoadRestrictionsNone infrastructure/kubernetes/observability | kubectl apply -f - >/dev/null

echo "== waiting: data stores, topics, then the applications"
kubectl -n $NS rollout status deploy/postgres --timeout=240s
kubectl -n $NS rollout status deploy/kafka --timeout=300s
kubectl -n $NS wait --for=condition=complete job/kafka-topics-init --timeout=300s
kubectl -n $NS rollout status deploy/redis --timeout=120s
kubectl -n $NS rollout status deploy/discovery-server --timeout=300s
for d in vehicle-service station-service grid-capacity-service allocation-service charging-session-service metering-service incident-recovery-service api-gateway frontend; do
  kubectl -n $NS rollout status deploy/$d --timeout=420s
done
echo "== GridPulse is up in namespace $NS. Access (separate terminals):"
echo "   kubectl -n $NS port-forward svc/api-gateway 8080:8080     # authenticated API  -> http://127.0.0.1:8080"
echo "   kubectl -n $NS port-forward svc/frontend 5173:80           # control center    -> http://127.0.0.1:5173"
echo "   bash scripts/k8s-status.sh   |   bash scripts/k8s-smoke.sh"
