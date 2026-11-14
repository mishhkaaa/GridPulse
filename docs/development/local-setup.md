# Local Setup

## 1. Prerequisites

| Tool | Needed version | State on the machine used for initialization (2026-11-13) |
|---|---|---|
| Git | any recent | installed |
| Docker Desktop with Compose v2 | Docker 29.x tested | installed (29.2.0), daemon had to be started manually |
| JDK | **21** (build target); JDK 25 also works with `release 21` | JDK **25.0.2** installed, JDK 21 not installed (OD-01) |
| Maven | 3.9+ or the Maven Wrapper | **not installed** (OD-02: use wrappers) |
| Node.js / npm | 20+ | Node 26.4.0 installed |
| Python | 3.11+ | 3.13.7 installed |
| k6 | latest | not checked (needed only for experiments; can run via `docker run grafana/k6`) |

`bash scripts/check-env.sh` prints this for your machine. On Windows use **Git Bash** for the `.sh` scripts (or WSL). Git Bash rewrites paths beginning with `/` in arguments passed to Docker; prefix commands with `MSYS_NO_PATHCONV=1` when you pass container paths.

## 2. First-time setup
```bash
cp .env.example .env                 # edit passwords; if port 6379 is taken set REDIS_PORT=6380
pip install jsonschema openapi-spec-validator pyyaml
python scripts/validate-contracts.py # contracts, simulator schema, doc links
bash scripts/infra-up.sh             # postgres, redis, kafka (+ topics)   [profile: infra]
bash scripts/infra-up.sh obs         # prometheus, tempo, grafana          [profile: obs]
```
Verified endpoints after startup (see [09 §5](../architecture/09-deployment.md)): Postgres `localhost:5432`, Redis `localhost:6379|REDIS_PORT`, Kafka `localhost:9092`, Prometheus http://localhost:9090, Grafana http://localhost:3000 (login from `.env`), Tempo http://localhost:3200/ready.

## 3. Useful commands
```bash
docker compose --env-file .env -f infrastructure/docker/docker-compose.yml --profile infra --profile obs ps
MSYS_NO_PATHCONV=1 docker exec gridpulse-kafka-1 /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:19092 --list
docker exec gridpulse-postgres-1 psql -U postgres -Atc "select datname from pg_database"
bash scripts/infra-down.sh           # stop, keep data
bash scripts/infra-down.sh --volumes # stop and DELETE all data
```
Re-initialising PostgreSQL (the init script runs only on an empty volume): `infra-down.sh --volumes`, then `infra-up.sh`.

## 4. Running the Person 2 standalone stack
From the repository root in Git Bash, run `bash scripts/infra-up.sh`, then `bash scripts/p2-up.sh --build --fast`. This starts the four Person 2 services and Person 1 stubs; `python tests/integration/p2_smoke.py` checks the local flow. Stop those local processes with `bash scripts/p2-down.sh`. On this Windows machine use `POSTGRES_PORT=5433` and `REDIS_PORT=6380` in the ignored `.env` to avoid unrelated services. Use the root Maven wrapper (`./mvnw`, or `mvnw.cmd` in PowerShell) and Java 21 or newer. Stop the local service processes before rebuilding their locked jars. Gateway and discovery are not yet available here. Simulator: `cd simulator && pip install -e . && python -m gridpulse_sim run scenarios/<file>.json`.

Alternatively, after packaging the four jars and stopping host service processes, `docker compose --env-file .env -f infrastructure/docker/docker-compose.yml --profile infra --profile apps up -d --build` starts the Person 2 application containers. They use the internal Postgres, Redis and Kafka addresses. Once all four container health endpoints are UP, `bash scripts/p2-up.sh --fast` recognizes them and starts the host-side stubs, which Incident reaches through `host.docker.internal`; do not invoke it before the container health checks succeed, or it can start host processes on the same ports. Stop only these containers with the explicit `docker compose ... stop vehicle-service station-service metering-service incident-recovery-service`; stop the host stub with `bash scripts/p2-down.sh`. For the fast smoke profile set `HEARTBEAT_TIMEOUT_SEC=6`, `PROGRESS_MIN_INTERVAL_MS=500`, `TELEMETRY_SILENT_AFTER_SEC=45` and `RECONCILIATION_INTERVAL_MS=15000` in the Compose environment before starting them.

## 5. Working on a subset
Grid only: infra + grid service. Allocation: infra + allocation + Prism/WireMock mocks of Grid and Station ([parallel-workflow §5](parallel-workflow.md)). Turn the `obs` profile off when not needed (saves ~1.4 GB).

## 6. Troubleshooting
| Symptom | Cause / fix |
|---|---|
| `port is already allocated` on 6379 | another local Redis; set `REDIS_PORT` in `.env` |
| `kafka-init` exits non-zero | broker not healthy yet; `docker logs gridpulse-kafka-init-1`; rerun `infra-up.sh` |
| Docker commands fail with "cannot connect to docker API" | start Docker Desktop |
| Prometheus targets DOWN | the services are not running (expected), or not exposing `/actuator/prometheus` |
| Grafana returns nothing for 30-60 s after first start | first-run DB migrations; wait |
