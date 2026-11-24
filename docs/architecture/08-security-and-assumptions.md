# 08 - Security and Assumptions

## 1. Security posture
Since [ADR-0020](../decisions/0020-gateway-jwt-authentication-and-kubernetes-deployment.md) (which supersedes ADR-0011) **the API gateway authenticates and authorizes every business request**: `POST /api/v1/auth/login` issues a short-lived HS256 JWT (BCrypt-checked credentials from the environment, roles `OPERATOR` and `ADMIN`); the gateway validates signature, expiry, issuer and audience; missing/invalid/expired tokens get `401`, insufficient roles `403` (problem+json). Business services do **not** authenticate: they are reachable only through the gateway (ClusterIP Services in Kubernetes, no external exposure; direct host ports exist only in the host-process development mode).

| Assumption | Consequence |
|---|---|
| The cluster network inside the namespace is trusted (A-8) | Plain HTTP and plain-text Kafka between pods; no mTLS; NetworkPolicies are defence in depth and only enforced when the CNI supports them |
| Only simulated data; no personal data | `registrationNumber` values are fictitious. No PII is stored. |
| Two development accounts provisioned from environment variables | No user store, no password reset, no token revocation before `exp`, no lockout (BCrypt cost 10 only); documented in KNOWN-LIMITATIONS |
| TLS terminates nowhere | Local access through `kubectl port-forward` on 127.0.0.1; tokens would be sniffable on an untrusted network |

Public paths: `POST /api/v1/auth/login` and CORS preflight. Admin-only (`ADMIN` role): DLQ, replays, reconciliation, station offline/online, charger fault/recover, incident resolve, feeder capacity change. The previous `X-Admin-Token` mechanism no longer exists.

## 2. Hygiene that **is** required now
- Secrets only via environment / `.env` (git-ignored); `.env.example` has placeholders only. Never commit credentials; CI has none.
- One DB role per service with access to only its database (enforced; verified 2026-11-13: `gp_session` is refused on `grid_db`).
- Input validation on every API (Bean Validation) with bounds (see OpenAPI); reject unknown enum values; limit page size to 200; limit request body size (Spring `max-http-request-header-size` default, `server.tomcat.max-swallow-size`).
- No stack traces or SQL in error bodies ([error-handling](../contracts/error-handling.md)).
- Actuator: only `health`, `info`, `prometheus` exposed over HTTP.
- Dependency hygiene: use the Spring Boot / Spring Cloud BOMs; enable Dependabot later (stretch). Docker images pinned to explicit tags.

## 3. Path to real security (documented, not built)
An OIDC provider instead of two env-provisioned accounts, `DEVICE` role for telemetry producers, token revocation, TLS; Kafka SASL/TLS and per-service ACLs by topic ownership; DB credentials from a secret manager. None of this changes service boundaries or contracts except adding `Authorization` and 401/403 responses.

## 4. Global assumptions (referenced by other documents)

| ID | Assumption |
|---|---|
| A-1 | Single Kafka broker, replication factor 1 in dev. Durability claims for "accepted commands" hold for process crashes and restarts, **not** for loss of the Kafka/Postgres volume. |
| A-2 | Clock skew between services is small (same host). Expiry decisions use the **Grid DB server clock** (`now()` in SQL) so only one clock matters for reservations. |
| A-3 | Simulated time may run faster than wall-clock (see [simulator doc](../../simulator/README.md)); *all service-side timers (TTL, heartbeat timeout, pause grace) are wall-clock*. The simulator scales its own behaviour (heartbeat interval, reading interval) to fit; `departureAt` in API requests is simulated time translated by the simulator to wall-clock-consistent timestamps. |
| A-4 | Telemetry is lossy-tolerant; commands/requests are not. |
| A-5 | One Grid Capacity Service instance in the MVP; multiple instances are safe by design (row locks) but are not part of the baseline experiments. |
| A-6 | The laptop has 16 GB RAM: the whole stack is sized for that (JVM `-Xmx` 256-384 MB per service, infra containers capped in compose). |
| A-7 | Only the versions in [ADR-0002](../decisions/0002-technology-baseline.md) are supported. |
| A-8 | Traffic inside the cluster/compose network between pods and to Kafka/PostgreSQL is trusted and unencrypted; authentication happens at the gateway only ([ADR-0020](../decisions/0020-gateway-jwt-authentication-and-kubernetes-deployment.md)). |

## 5. Unresolved items
Tracked in [open-decisions.md](../decisions/open-decisions.md).
