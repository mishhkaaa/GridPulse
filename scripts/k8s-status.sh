#!/usr/bin/env bash
# Read-only status of the GridPulse deployment on Minikube: node, pods, services, deployments, volumes, resource usage.
export PATH="$PATH:$HOME/scoop/shims:$HOME/AppData/Local/Programs/DockerDesktop/resources/bin"
NS=gridpulse
echo "== minikube";  minikube status 2>&1 | head -8
echo "== nodes";     kubectl get nodes -o wide
echo "== deployments"; kubectl -n $NS get deploy
echo "== pods";      kubectl -n $NS get pods -o wide
echo "== services";  kubectl -n $NS get svc
echo "== persistent volumes"; kubectl -n $NS get pvc
echo "== jobs";      kubectl -n $NS get jobs
echo "== usage (metrics-server, may be empty for the first minute)"; kubectl -n $NS top pods 2>&1 | head -25
