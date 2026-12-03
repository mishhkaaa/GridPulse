# Known limitations

Each item says what is true, why, and whether it blocks "VERIFIED COMPLETE" (see [FINAL-ACCEPTANCE-MATRIX](FINAL-ACCEPTANCE-MATRIX.md)).

## Verification gaps
| # | Limitation | Blocks completion? |
|---|---|---|
| 1 | **GitHub Actions has never been observed.** Private repository, no CLI/token in this environment. See [CI-VERIFICATION](CI-VERIFICATION.md). | Yes (mandatory criterion) |
| 2 | **No six-hour soak has been completed** ([SOAK-TEST-RESULTS](SOAK-TEST-RESULTS.md): NOT RUN). | Yes (mandatory criterion of the earlier sprint; not part of the evaluation rubric) |
| 3 | The Grafana dashboards are verified by query execution and provisioning, **not by screenshots** (headless Edge cannot start with ~0.4 GB of host RAM free). | No (documented) |
| 4 | `compose-up.sh full` was not executed as such; the equivalent `iso-env.sh up --build` was. The browser end-to-end test was not repeated against the containerised frontend. | No, but it is a gap |
| 5 | The single root `./mvnw -B verify` was not run in one go (modules were run one by one). | No |
| 6 | The new Station grace test was not run against the old code to prove it fails there; this is reasoned, not demonstrated. | No |

## Environment constraints (affect how far the numbers can be trusted)
- **Everything runs on one laptop**: 7 services (512-640 MiB limits), gateway, Eureka, PostgreSQL, Kafka, Redis, Prometheus, Tempo, Grafana, the frontend and the load driver. Throughput and latency are properties of this machine, not of the architecture.
- Windows host sleep invalidates long runs; `scripts/keep-awake.ps1` mitigates it but is not a persistent runner.
- Docker Desktop's IPv6 `localhost` forwarding stalls; tooling uses `127.0.0.1`.
- k6 is not installed; the load driver is a Python open-loop generator (`tests/performance/load.py`).

## Authentication and Kubernetes (rubric sprint, ADR-0020)
- Two env-provisioned accounts only; no user store, password reset, token revocation before `exp` (30 min), or login lockout (BCrypt cost 10 slows brute force; the login route is not behind the gateway rate limiter). HS256 with one shared secret; no TLS (port-forward on 127.0.0.1).
- Business services do not authenticate. Protection = ClusterIP only, no Ingress, port-forward only. NetworkPolicies are present; a connection from another namespace was observed BLOCKED, but enforcement by this CNI was not proven with a no-policy control.
- Single replica per service and a single PostgreSQL/Kafka node: when a service's only Pod restarts, that service is unavailable for roughly 40-110 s on this laptop (the gateway answers controlled 502/503 problem+json). No HA tested.
- The observability overlay does not fit next to the core stack in the 6 GB Minikube node under load (node at 5.5 GB, probes time out); dashboards were not re-validated on Kubernetes. Cold start (image pulls + ten JVMs) takes 25-40 minutes here.
- Performance numbers in PERFORMANCE-RESULTS were measured **before** authentication and on Compose; they are not authenticated-stack or Kubernetes numbers.
- `compose-up.sh full` was not re-executed after the authentication change (config validated only).

## Application limitations
- A charger's real-time occupancy is not part of Allocation's read model; Allocation skips chargers *it* has allocated and otherwise relies on Station's claim (409) as the authority. Under heavy contention many claim attempts return 409 (bounded by `gridpulse.allocation.max-claim-attempts`, default 25).
- Allocation's retry queue ticks every 10 s and re-evaluates 20 requests per tick (config), so waiting requests are admitted slowly when capacity frees up without an event trigger.
- Allocation and Session run as single instances; no multi-node high availability was tested. Eureka is a single node with self-preservation off (development setting).
- The `Idempotency-Key` replay returns the same resource in its *current* state, not a byte-identical stored response.
- Person 1 still uses the Jackson 2 API under Boot 4.
- Kafka producer spans are not emitted (the stored `traceparent` links the consumer span to the originating span).
- CP-1 (`DEADLINE_INFEASIBLE` in `charging.failed.reason`) is deferred.

## Dependency advisories
`npm audit --omit=dev` reports **0 vulnerabilities** with `react-router-dom` 7.18.7 (2026-12-03). The package was upgraded from 6.30.6 during the pre-merge audit because a newly published high-severity advisory (ReDoS in `matchPath`/`matchRoutes`, fixed only in 7.18.7) made CI's `--audit-level=high` gate fail. Unit tests (29), lint, typecheck and the production build pass on v7; the browser end-to-end test (`npm run e2e`) and a manual click-through were **not re-run** against v7 (no running stack at that time). Advisories are time-dependent: re-run the audit before relying on this.

## Security assumptions
Local development passwords from `.env.example`; no TLS; no end-user authentication (the gateway has a per-client rate limit and an operator token for admin endpoints only); the simulation-control API is loopback-only with an allow-list. This is a simulation platform, not a production deployment.
