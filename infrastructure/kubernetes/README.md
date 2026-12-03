# GridPulse on Kubernetes (Minikube)

Namespace `gridpulse`. Decision record: [ADR-0020](../../docs/decisions/0020-gateway-jwt-authentication-and-kubernetes-deployment.md). Docker Compose (`infrastructure/docker/`) remains a supported alternative; do not run both application stacks at the same time on a 16 GB laptop (`scripts/k8s-up.sh` stops, never removes, running GridPulse Compose containers).

## Layout
| Path | Content |
|---|---|
| `base/namespace.yaml` | the `gridpulse` namespace |
| `base/infra/` | PostgreSQL (PVC, init ConfigMap creating 7 databases + 7 roles), Redis (ephemeral), Kafka KRaft (PVC) + `kafka-topics-init` Job |
| `base/apps/` | **generated** by `python scripts/dev/gen_k8s.py`: Eureka, gateway, the seven business services, frontend: Deployment + ClusterIP Service each, startup/readiness/liveness probes, requests/limits |
| `base/network-policies.yaml` | defence in depth (enforced only if the CNI enforces NetworkPolicy; the smoke test reports what it observed) |
| `base/kustomization.yaml` | ConfigMaps are generated from the Compose init files (`infrastructure/database/init`, `infrastructure/kafka`) so there is one source |
| `observability/` | optional overlay = base + Prometheus, Tempo, Grafana (same dashboards and datasources as Compose) |
| `secrets.example.yaml` | template only; the real Secret is created by `scripts/k8s-up.sh` from `.env` |

## Run
```bash
cp .env.example .env            # then set real values (JWT secret >= 32 chars, passwords). .env is git-ignored.
bash scripts/k8s-up.sh --build  # starts Minikube (docker driver), builds images INTO minikube, applies, waits
bash scripts/k8s-up.sh --build --obs   # + Prometheus/Tempo/Grafana
bash scripts/k8s-status.sh
bash scripts/k8s-smoke.sh       # deployment, database isolation, security, communication evidence
python tests/k8s/resilience.py  # Allocation outage + Pod self-healing
bash scripts/k8s-down.sh        # stop (data kept) ; --delete removes the namespace and its volumes
```
Access is by port-forward only (nothing is exposed outside the cluster):
```bash
kubectl -n gridpulse port-forward svc/api-gateway 8080:8080   # authenticated API
kubectl -n gridpulse port-forward svc/frontend 5173:80        # React control center
kubectl -n gridpulse port-forward svc/kafka 9092:9092         # only for host-side tools (simulator telemetry); Kafka advertises 127.0.0.1:9092 on this listener
kubectl -n gridpulse port-forward svc/grafana 3000:3000       # with --obs
```
Test tools use `GRIDPULSE_RUNTIME=k8s` (PostgreSQL/Kafka access through `kubectl exec`) and the gateway on `127.0.0.1:8080`.

## Memory (measured numbers are in DEPLOYMENT-VERIFICATION)
Minikube node: 6 CPUs / 6144 MB (`MK_CPUS`, `MK_MEMORY`). Requests/limits per pod are in the generated manifests; JVM heap follows the container limit (`-XX:MaxRAMPercentage=75`, as in Compose).

## Why these choices
* `enableServiceLinks: false` everywhere: a Service named `kafka` otherwise injects `KAFKA_PORT=tcp://...`, which breaks the Kafka image.
* Kafka's Service is headless with `publishNotReadyAddresses`: the broker must reach its own advertised name before it is Ready.
* PostgreSQL/Kafka use `Recreate` + a ReadWriteOnce PVC (single writer). Redis has no volume by design (ADR-0010).
* The gateway management port (8090: health, Prometheus) is not in the public Service; the observability overlay adds an internal `api-gateway-management` Service for scraping.
