# GridPulse: start the project from a fresh clone (Windows + Minikube)

For a teammate who has just pulled the repository and wants GridPulse running on Minikube, with the dashboard open, in about 30 minutes (the first start is slow because it builds ten images).
Everything below was run on the author's machine (Windows 11, Docker Desktop, Git Bash). Background: [PROJECT-GUIDE.md](PROJECT-GUIDE.md), architecture picture: [gridpulse-architecture.svg](architecture/gridpulse-architecture.svg), evaluation evidence: [final/EVALUATION-RUBRIC.md](final/EVALUATION-RUBRIC.md).

## 0. What you get
Seven Spring Boot services, an API gateway with JWT login, Eureka, Kafka, PostgreSQL (one database per service), Redis, Tempo and a React dashboard, all in one Minikube cluster (namespace `gridpulse`). Nothing is exposed outside the cluster; you reach it with `kubectl port-forward`.

## 1. Install once
| Tool | Version used | Notes |
|---|---|---|
| Docker Desktop | current | Settings > Resources: give it **at least 8 GB memory**. Keep it running. |
| Minikube | 1.39 | `scoop install minikube` or the official installer |
| kubectl | any recent | Docker Desktop ships one; check `kubectl version --client` |
| JDK | 21 or newer (25 works) | for `./mvnw`; no separate Maven needed |
| Python | 3.11+ | `pip install -e "simulator[dev]"` (installs httpx, confluent-kafka, numpy, jsonschema, pytest) |
| Node.js | 20+ | only for `npm test`; the dashboard image builds inside Docker |
| Git Bash | with Git for Windows | the repo scripts are bash scripts; run them from Git Bash |

The laptop needs roughly **6 GB free for the Minikube node** on top of Docker. Close heavy apps first. Grafana and Prometheus do not fit next to everything else, so they are off by default.

## 2. Create your own `.env` (never commit it)
`.env` is git-ignored and holds all secrets. In the repo root, in Git Bash:
```bash
cp .env.example .env
python -c "import secrets; print(secrets.token_urlsafe(48))"   # run it, paste the result as GRIDPULSE_JWT_SECRET (needs 32+ characters)
```
Edit `.env` and set **every** password to a value you choose: `POSTGRES_ADMIN_PASSWORD`, `GP_DB_PASSWORD`, `GRAFANA_ADMIN_PASSWORD`, `GRIDPULSE_JWT_SECRET`, `GRIDPULSE_ADMIN_PASSWORD`, `GRIDPULSE_OPERATOR_PASSWORD`. The dashboard users are `admin` and `operator` with those two passwords. The deploy script refuses to start if one is empty.

## 3. Build and deploy
Docker Desktop must be running.
```bash
./mvnw -q -B -DskipTests package        # builds all jars (the Dockerfiles copy them); a few minutes the first time
bash scripts/k8s-up.sh --build          # starts Minikube (6 CPUs, 6 GB), builds and loads 10 images, applies the manifests, waits for every Deployment
```
Expect 10-20 minutes the first time. The script stops (never deletes) any GridPulse Docker Compose stack, because the cluster needs the memory. If it ends with "GridPulse is up in namespace gridpulse", continue. Re-running it later is safe and fast (no `--build` needed unless code changed).

Check it:
```bash
kubectl get pods -n gridpulse -o wide        # every pod 1/1 Running (kafka-topics-init shows Completed)
kubectl get services -n gridpulse
bash scripts/k8s-status.sh
```
Grafana and Prometheus show 0/0 on purpose.

## 4. Open access (one terminal each, leave them running)
```bash
kubectl -n gridpulse port-forward svc/api-gateway 8080:8080      # API    http://127.0.0.1:8080
kubectl -n gridpulse port-forward svc/frontend 5173:80           # UI     http://127.0.0.1:5173
kubectl -n gridpulse port-forward svc/kafka 9092:9092            # needed by the simulator and the demo telemetry
kubectl -n gridpulse port-forward svc/tempo 3200:3200            # optional: traces
kubectl -n gridpulse port-forward svc/discovery-server 8761:8761 # optional: Eureka
```
A port-forward dies when its pod is replaced (for example after a restart); just run it again.

## 5. Start the local helper for the dashboard's Demo tools / Simulation pages
The browser cannot run commands, so two dashboard pages talk to a small local API (admin-only; it can start simulations, scale **only** `allocation-service`, send station heartbeats and simulated charger meter readings). Run it from the `simulator` folder with `.env` loaded.

Git Bash:
```bash
cd simulator && set -a; . ../.env; set +a; python -m gridpulse_sim.control --host 0.0.0.0 --port 8099
```
PowerShell (from the repo root):
```powershell
cd simulator; Get-Content ..\.env | Where-Object { $_ -match '^\s*[^#\s][^=]*=' } | ForEach-Object { $k,$v = $_ -split '=',2; [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim().Trim('"'), 'Process') }; python -m gridpulse_sim.control --host 0.0.0.0 --port 8099
```
`--host 0.0.0.0` is needed because the dashboard pod reaches your PC through Docker's bridge; allow it in the Windows Firewall prompt (private network). Every action on it needs an ADMIN token checked by the gateway. Keep the window open. **Run only one copy**: on Windows two programs can listen on the same port and requests go to the old one (symptom: "no such resource /demo/resilience", HTTP 404).

## 6. Use it
Open http://127.0.0.1:5173 and log in as `admin` (everything) or `operator` (admin actions return 403).

A session that works end to end (all on the dashboard):
1. **Vehicles**: register a vehicle, e.g. battery 60, max power 22, CCS2.
2. **Simulation control** page: run the `real-flow` scenario once; it creates feeders and stations (or create your own through the API, see `viva-prep/demo_one_session.py`, which creates a `DEMO-...` feeder, station and vehicle and runs one session while printing every step).
3. **Charging stations**: a station must be **ONLINE**. Click Bring online; the keep-alive in the helper then sends heartbeats so it stays online (without it a station goes OFFLINE after 15 s).
4. **Charging sessions** > New charging request: vehicle, that station, 20 -> 80 %, departure **300** minutes. Within seconds: REQUESTED -> RESERVED -> CHARGING; with demo telemetry on (default) it reaches COMPLETED in a few minutes.
5. **Grid management** shows committed power under capacity. If you lower a feeder's capacity for a demo, **restore it afterwards**.
6. **Demo tools**: "Take Allocation service down" shows the other four services still answering and only Allocation returning a controlled 503; then "Restore".

Command-line checks:
```bash
bash scripts/k8s-smoke.sh               # 63 checks, about 3 minutes
python tests/k8s/resilience.py          # Allocation outage + pod self-healing, 30 checks
python viva-prep/demo_one_session.py    # one narrated session through the gateway (needs .env loaded)
```

## 7. Tests (no cluster needed)
```bash
./mvnw -B test                                   # all Java modules (Docker needed for Testcontainers)
cd simulator && python -m pytest tests -q        # 89 tests
cd frontend && npm ci && npx vitest run          # 33 tests
python scripts/validate-contracts.py             # contracts and doc links
```

## 8. Stop and resume
```bash
bash scripts/k8s-down.sh        # stops Minikube, keeps all data
bash scripts/k8s-up.sh          # starts it again later (no --build)
```
Never run `minikube delete` or `kubectl delete namespace gridpulse` unless you want to lose the data.

## 9. Problems you will probably hit
| Symptom | Cause and fix |
|---|---|
| `k8s-up.sh`: "Docker daemon is not running" | Start Docker Desktop and wait for "Engine running". `minikube status` shows "unknown state" until then. |
| Pods `Pending` or probes time out | Not enough memory. Docker Desktop memory to 8 GB, close other apps, `kubectl top nodes`. Do not start Grafana/Prometheus. |
| Pods restart 1-3 times right after start | Normal cold start while Kafka and PostgreSQL come up; they settle. |
| Gateway answers 401 | Correct without a token. Log in; check `GRIDPULSE_*` in `.env` and that you re-ran `k8s-up.sh` after changing it (the secret is created from `.env`). |
| Dashboard Demo tools shows "no such resource" (404) | Two copies of the local helper are running, or an old one. Stop all `gridpulse_sim.control` processes (`Get-NetTCPConnection -LocalPort 8099 -State Listen`), start one. |
| Demo tools: "Cluster not reachable" | `kubectl` is not on the helper's PATH. Start the helper from a shell where `kubectl get pods -n gridpulse` works. |
| Session `FAILED` / `DEADLINE_INFEASIBLE` | The vehicle cannot charge that much by the departure time at its max power (36 kWh at 11 kW needs about 3.3 h). Raise the departure minutes or lower the target. Correct behaviour. |
| Session stays `WAITING` / `NO_CAPACITY` | The feeder is too small (check Grid management; a feeder left at 5 kW after a demo), or no ONLINE station with a free charger. |
| Session `PAUSED`, reason `CHARGER_FAULTED` | No meter readings arrived (`TELEMETRY_SILENT`). Turn **Demo telemetry** on in Demo tools (and make sure the Kafka port-forward on 9092 is up), then Resume. |
| Station shows OFFLINE | No heartbeats for 15 s. Bring online again; keep the helper running (its keep-alive does the heartbeats). |
| `kubectl exec ... /opt/...` fails in Git Bash with `C:/Program Files/Git/...` | Git Bash rewrites paths. `export MSYS_NO_PATHCONV=1` first. |
| Port-forward stopped | The pod behind it was replaced. Run the command again. |

## 10. Rules of the repository (short)
Do not commit `.env`, tokens or passwords. Contracts (OpenAPI, event schemas, topics, enums, state machine) change only through [contract-change-policy](contracts/contract-change-policy.md). Work in your own services (see [CLAUDE.md](../CLAUDE.md) for ownership), use a `feature/*` branch and a PR, and keep the docs in sync with what you change.
