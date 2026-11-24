# Deployment verification

Status vocabulary: Implemented / Executed / Verified / Not verified / Blocked. Machine: Windows 11, Intel i5-13420H (12 logical CPUs), 15.6 GB RAM, **Docker VM 8.1 GB**, Docker Engine 29.9.3, Compose v5.7.0.

## 1. Two deployment modes
| Mode | Command | Status |
|---|---|---|
| Host processes (development, original tests) | `bash scripts/infra-up.sh` + `bash scripts/stack-up.sh --build --fast --gateway` | Verified (previous sprint, and used for the host-process chaos runs) |
| **Containers: the full stack** | `bash scripts/iso-env.sh up --build` (project `gridpulse-iso`), or `bash scripts/compose-up.sh full --build` (project `gridpulse`) | **Verified for `iso-env.sh up` on 2026-11-20..22**; `compose-up.sh full` uses the same compose file and profiles but was not itself executed |

## 2. What was executed
`bash scripts/iso-env.sh up --build` builds the jars with the Maven wrapper, builds 10 images (7 services, discovery server, gateway, frontend) and starts 16 containers: PostgreSQL, Redis, Kafka (+ topic init), Prometheus, Tempo, Grafana, Eureka, gateway, frontend and the seven services. Startup is sequenced by Compose health conditions (database healthy, topics created, Eureka healthy before the gateway).

| Check | Result | Evidence |
|---|---|---|
| 7 business services report UP | 7/7 | `.../actuator/health` on 8081-8087 |
| Eureka registry | 8 instances UP (7 services + gateway) | registry JSON |
| Gateway routes + frontend proxy | `/api` -> gateway 200; `/prom/api/v1/query` 200; Prometheus admin and config paths 403; SPA fallback 200 | curl against the nginx container |
| Fresh databases and migrations | all 7 databases migrated, no business rows, no active reservations, outbox empty | `env-check-gridpulse-iso-clean-20261122T193628Z.json` |
| Deterministic fixture | `small` seed 11 asserted (20 vehicles, 3 stations, 6 chargers, 1 feeder) | `env-check-gridpulse-iso-fixture-20261120T195608Z.json` |
| Real 12-step charging workflow through the gateway | PASS | `real-flow-20261120T195629Z.json` |
| Frontend browser end-to-end against the containers | **NOT RUN on containers** (the earlier 11/11 run was against the host-process stack through the Vite dev server) | |
| Kafka recovery on containers | PASS: metering-kill, station-kill, duplicate-delivery (docker kill/start) | `chaos-iso/` |
| Trace across services | PASS, 21 spans | `real-trace-20261122T192227Z.json` |

## 3. Resource usage (measured, `docker stats --no-stream`, idle after startup)
Services 260-445 MiB each (limits 512-640 MiB), Kafka ~480 MiB of 1 GiB, Eureka ~215 MiB of 256 MiB, gateway ~260 MiB of 384 MiB, Postgres ~170 MiB, Grafana ~175 MiB, Prometheus ~85 MiB, Tempo ~65 MiB at idle, frontend ~10 MiB. Total about **3.7 GB of the 8.1 GB Docker VM** at idle. The host must have the development stack stopped (`bash scripts/iso-env.sh pause-dev`: stops the host JVMs and the dev containers without deleting anything); with it running the host had 0.33 GB free.

## 4. Defects found by the deployment run
| Defect | Fix |
|---|---|
| Tempo OOM-killed (exit 137, `OOMKilled=true`) at a 512 MB limit | limit raised to 1 GB |
| Frontend container "unhealthy": the probe used `localhost`, which resolved to IPv6 while nginx listened on IPv4 | probe uses `127.0.0.1`; nginx also listens on `[::]:80` |
| Frontend image build context shipped `node_modules` (47 MB) | `.dockerignore` for every image context |
| Windows: `localhost` -> IPv6 stalls (30 s) on Docker Desktop port forwards | all tools and Kafka's advertised listener use `127.0.0.1` |
| Compose Prometheus had no simulator job | `gridpulse-simulator` job added |
| `iso-env.sh up` refused to re-run because it mistook its own published ports for a host stack | guard now checks host-process ports only when the isolated project is not already running |

## 5. Security-relevant configuration (verified by reading the compose file and by probing)
PostgreSQL, Redis, Kafka, Prometheus, Tempo and Grafana publish on `127.0.0.1` only; the gateway management port 8090 is not published; the frontend proxy exposes only Prometheus instant queries; operator endpoints through the gateway need `X-Admin-Token`; `.env` is git-ignored and only `.env.example` (placeholder passwords) is committed.

## 6. Isolation and reset (Phase 1)
The isolated project has its own volumes (`gridpulse-iso_pgdata`, `_kafkadata`, `_promdata`, `_tempodata`, `_grafanadata`). `bash scripts/iso-env.sh reset --confirm gridpulse-iso` (requires `GRIDPULSE_ALLOW_TEST_RESET=1`) removes only those; every refusal path was exercised (no flag, wrong confirmation, the dev project name, an arbitrary name). The reset was executed once on 2026-11-22; afterwards the five dev volumes `gridpulse_*` were still present. The development database was not modified by anything in this sprint (its containers were stopped, not removed).

## 7. Not verified
`compose-up.sh full` executed as such; a cold build on a machine with less than 8 GB of Docker memory; image scanning; multi-host deployment.

## 8. Kubernetes (Minikube) deployment - executed 2026-11-24 (rubric sprint)
Minikube v1.39.0, Docker driver, containerd, Kubernetes v1.37.0, 1 node with 6 CPUs / 6 GB (inside the 7.6 GB Docker VM). Manifests: `infrastructure/kubernetes/` ([README](../../infrastructure/kubernetes/README.md)); scripts `scripts/k8s-up.sh|k8s-status.sh|k8s-smoke.sh|k8s-down.sh`. Result: 13 Deployments Ready, all Services ClusterIP, PVCs Bound, 7 databases migrated, 16 topics, Eureka 8 UP, authenticated gateway, frontend, full real workflow PASS, trace across 7 services, resilience 30/30. Per-criterion evidence: [EVALUATION-RUBRIC](EVALUATION-RUBRIC.md).

Measured resource use: the application stack alone (13 pods) ran at about 3.2-4 GB of the 6 GB node. Adding Prometheus + Tempo + Grafana pushed the node to 5.5 GB of 6 GB and probes started timing out across the cluster; **the observability overlay therefore could not run together with the core stack on this laptop during load**. Tempo was kept for the trace check and Grafana/Prometheus were scaled to zero. The overlay manifests render and apply, and Prometheus, Tempo and Grafana each started (Grafana `/api/health` ok, Tempo ready, Prometheus ready after a config fix); dashboard queries were **not re-validated on Kubernetes** (still verified on Compose, see OBSERVABILITY-VERIFICATION).
Cold start is slow: first image pulls from the internet (about 500 KB/s here) and ten JVMs starting together took roughly 25-40 minutes; a warm restart takes a few minutes.

Defects found by this deployment and fixed: gateway health probe 401 (Spring Security guarded the management port), Kafka exec-probe CPU starvation, nginx capability drop, `KAFKA_PORT` service-link injection, short startup probes, containerd vs `docker-env`, 502 vs 503 for an unreachable backend, Prometheus config derived with a stray key.

Not verified: `compose-up.sh full` after the authentication change (compose file updated and `config`-validated only), a cold build on a machine with less than 8 GB for Docker, NetworkPolicy enforcement proof, multi-node.
