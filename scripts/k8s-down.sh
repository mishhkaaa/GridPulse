#!/usr/bin/env bash
# Stops GridPulse on Minikube.
#   bash scripts/k8s-down.sh            scale all deployments to 0 and stop Minikube (keeps the cluster, images and PERSISTENT VOLUMES)
#   bash scripts/k8s-down.sh --delete   delete the `gridpulse` namespace (including its PVCs = the data); Minikube itself is kept
# It never touches Docker Compose stacks and never runs `minikube delete`.
export PATH="$PATH:$HOME/scoop/shims:$HOME/AppData/Local/Programs/DockerDesktop/resources/bin"
NS=gridpulse
if [ "${1:-}" = "--delete" ]; then
  kubectl delete namespace "$NS" --wait=true
  exit 0
fi
kubectl -n $NS scale deploy --all --replicas=0 2>/dev/null || true
minikube stop
