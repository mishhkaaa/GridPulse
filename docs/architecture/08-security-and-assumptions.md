# 08 - Security and Assumptions

## 1. Security posture (MVP)
GridPulse is a local/lab simulation. **No authentication or authorization is implemented** ([ADR-0011](../decisions/0011-no-authentication-in-mvp.md)); this is a conscious scope decision, not an oversight. Compensating assumptions:

| Assumption | Consequence |
|---|---|
| All components run on one developer machine / trusted lab network | Plain HTTP, plain-text Kafka, no mTLS |
| The gateway is the only entry point meant for clients; service ports are bound for development convenience | In any shared deployment bind service ports to localhost/internal network only |
| Only simulated data; no personal data | `registrationNumber` values are fictitious. No PII is stored. |
| Admin/chaos endpoints (`/stations/{id}/offline`, `/feeders/{id}/capacity`, replay) are open | They exist for fault injection. Production would put them behind an `ADMIN` role. |

## 2. Hygiene that **is** required now
- Secrets only via environment / `.env` (git-ignored); `.env.example` has placeholders only. Never commit credentials; CI has none.
- One DB role per service with access to only its database (enforced; verified 2026-11-13: `gp_session` is refused on `grid_db`).
- Input validation on every API (Bean Validation) with bounds (see OpenAPI); reject unknown enum values; limit page size to 200; limit request body size (Spring `max-http-request-header-size` default, `server.tomcat.max-swallow-size`).
- No stack traces or SQL in error bodies ([error-handling](../contracts/error-handling.md)).
- Actuator: only `health`, `info`, `prometheus` exposed over HTTP.
- Dependency hygiene: use the Spring Boot / Spring Cloud BOMs; enable Dependabot later (stretch). Docker images pinned to explicit tags.

## 3. Path to real security (documented, not built)
Gateway validates JWT (OIDC provider), roles `OPERATOR`, `ADMIN`, `DEVICE`; services trust gateway-signed headers only on the internal network; Kafka SASL/TLS and per-service ACLs by topic ownership; DB credentials from a secret manager. None of this changes service boundaries or contracts except adding `Authorization` and 401/403 responses.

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

## 5. Unresolved items
Tracked in [open-decisions.md](../decisions/open-decisions.md).
