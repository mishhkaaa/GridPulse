# Real seven-service stack: startup and smoke test

Applies to `main` after integration sprint 1. **No Person 1 stubs are involved.** (`scripts/p2-up.sh` and `tests/stubs/` remain for standalone Person 2 work and are *not* evidence for the full system.)

## Prerequisites (Windows 11, Git Bash)

| Need | Check |
|---|---|
| Docker Desktop **running** | `docker info` answers. If `docker` is "not found" in Git Bash, add `C:\Users\<you>\AppData\Local\Programs\DockerDesktop\resources\bin` to PATH (the scripts do this for the author's machine). |
| Java 21+ | `java -version` (JDK 25 builds with `--release 21`) |
| Python 3.11+ with `pip install -e simulator[dev] jsonschema httpx confluent-kafka` | `python -m pytest -q simulator/tests` |
| `.env` | `cp .env.example .env`, then on this machine set `POSTGRES_PORT=5433` and `REDIS_PORT=6380` (a native Windows PostgreSQL owns 5432; another project's Redis owns 6379). A wrong DB port shows up as `password authentication failed for user "gp_*"`. |

## Start

```bash
bash scripts/infra-up.sh                 # PostgreSQL (7 DBs + roles), Redis, Kafka (16 topics)
bash scripts/stack-up.sh --build --fast  # builds all 7 modules with ./mvnw, starts the 7 services, waits for health
```
`--fast` shortens heartbeat timeout (6 s), progress interval (500 ms), reconciliation (15 s). JVMs start in parallel; **Allocation takes ~110 s** the first time, so allow 2-3 minutes. Logs: `.run/logs/<service>.log`.

| Service | Port | Service | Port |
|---|---|---|---|
| Vehicle | 8081 | Charging Session | 8085 |
| Station | 8082 | Metering | 8086 |
| Grid Capacity | 8083 | Incident & Recovery | 8087 |
| Allocation | 8084 | (Eureka disabled: `EUREKA_ENABLED=false`) | |

Health: `curl localhost:<port>/actuator/health` must say `"status":"UP"` for all seven.

## Smoke test (the 12-step workflow)

```bash
python tests/integration/real_flow.py
```
Runs `simulator/scenarios/real-flow.json` (seeded, deterministic plan hash), then verifies through the real APIs, Kafka (every event of the run vs the JSON Schemas) and the databases. Output: `docs/progress/evidence/real-flow-<UTC>.json`. Exit 0 only if every check passes. Expect ~2-4 minutes.

**Time model:** services judge deadlines in *wall-clock* hours, the simulator integrates charging in *simulated* time. A scenario is only physically meaningful if `energy / (wall-clock deadline)` stays below the vehicle limit. `real-flow.json` uses speed 4 for that reason; at speed 60 Allocation correctly answers `DEADLINE_INFEASIBLE`.

## Stop / rebuild

```bash
bash scripts/stack-down.sh               # stops only our jars (pid files + exact command-line match; never by port)
```
Windows locks a running jar: always stop before `./mvnw package`.

## Tests

```bash
./mvnw -B -DskipTests package                                   # all seven modules compile and package
bash scripts/mvn-quiet.sh services/grid-capacity-service test   # TC-G (needs Docker)
bash scripts/mvn-quiet.sh services/charging-session-service test
bash scripts/mvn-quiet.sh services/allocation-service test
```
`scripts/mvn-quiet.sh` hides the Kafka client config dump and prints only result lines.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `Could not find a valid Docker environment` in a Testcontainers test | Docker Desktop not running, or an old Testcontainers (<2) against Docker Engine 29 (HTTP 400). All modules use 2.0.5 since ADR-0019. |
| Service fails with `password authentication failed for user "gp_*"` | `POSTGRES_PORT` not exported (see Prerequisites). |
| `allocation-service` waits 100+ s | normal on first start (Hibernate + Flyway + Kafka listeners with 7 JVMs booting at once). |
| `./mvnw package` fails at `repackage` | a service is still running and holds its jar: `bash scripts/stack-down.sh`. |
