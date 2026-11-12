# API Catalog

> **Authoritative source:** the OpenAPI 3.1 files in [openapi/](openapi/) (validated by `scripts/validate-contracts.py`). This page is an index plus the cross-cutting rules. Shared schemas/parameters live in [openapi/common.yaml](openapi/common.yaml). Change process: [contract-change-policy.md](contract-change-policy.md).

## 1. Specs

| Service | Spec | Direct port | Gateway prefix(es) | Owner |
|---|---|---|---|---|
| Vehicle | [vehicle-service.yaml](openapi/vehicle-service.yaml) | 8081 | `/api/v1/vehicles` | Person 2 |
| Station | [station-service.yaml](openapi/station-service.yaml) | 8082 | `/api/v1/stations`, `/api/v1/chargers`, `/api/v1/claims` | Person 2 |
| Grid Capacity | [grid-capacity-service.yaml](openapi/grid-capacity-service.yaml) | 8083 | `/api/v1/feeders`, `/api/v1/reservations` | Person 1 |
| Allocation | [allocation-service.yaml](openapi/allocation-service.yaml) | 8084 | `/api/v1/allocations`, `/api/v1/policy` | Person 1 |
| Charging Session | [charging-session-service.yaml](openapi/charging-session-service.yaml) | 8085 | `/api/v1/sessions` | Person 1 |
| Metering | [metering-service.yaml](openapi/metering-service.yaml) | 8086 | `/api/v1/metering` | Person 2 |
| Incident & Recovery | [incident-recovery-service.yaml](openapi/incident-recovery-service.yaml) | 8087 | `/api/v1/incidents`, `/api/v1/reconciliation`, `/api/v1/dlq`, `/api/v1/replays` | Person 2 |

The gateway route table (path prefix -> `lb://<service-name>`) must equal the last column; gateway lead: Person 1.

## 2. Endpoint index (method, path, who calls it)

| Service | Endpoint | Primary caller |
|---|---|---|
| Vehicle | `POST/GET /vehicles`, `GET/PUT /vehicles/{id}` | simulator, dashboard |
| Station | `POST/GET /stations`, `GET /stations/{id}`, `POST /stations/{id}/heartbeat|offline|online` | simulator, dashboard |
| Station | `GET /chargers/{id}`, `POST /chargers/{id}/fault|recover` | simulator (fault injection) |
| Station | `POST /chargers/{id}/claims`, `DELETE /chargers/{id}/claims/{sessionId}`, `GET /claims` | **Allocation** (claim/release), **Incident** (list) |
| Grid | `POST/GET /feeders`, `GET /feeders/{id}`, `PUT /feeders/{id}/capacity`, `GET /feeders/{id}/audit` | simulator/admin, tests, Incident |
| Grid | `POST /reservations`, `GET /reservations`, `GET /reservations/{id}`, `DELETE /reservations/{id}`, `POST /reservations/{id}/confirm` | **Allocation** (create/delete), **Session** (confirm), **Incident** (list/delete) |
| Allocation | `GET /allocations`, `GET /allocations/{id}`, `GET /allocations/queue`, `GET/PUT /policy` | dashboard, operator |
| Session | `POST /sessions`, `GET /sessions`, `GET /sessions/{id}`, `GET /sessions/{id}/transitions`, `POST /sessions/{id}/cancel|pause|resume` | simulator, dashboard, **Incident** (list/cancel) |
| Metering | `GET /metering/readings`, `GET /metering/sessions/{id}/summary`, `GET /metering/feeders/{id}/load` | dashboard, tests |
| Incident | `GET /incidents`, `GET /incidents/{id}`, `POST /incidents/{id}/resolve`, `POST/GET /reconciliation/runs`, `GET /reconciliation/runs/{id}`, `GET /dlq`, `POST /dlq/{topic}/replay`, `GET /replays/{id}` | dashboard, operator, tests |

**Service-to-service REST calls (the only ones allowed):** Allocation -> Grid (`POST/DELETE /reservations`), Allocation -> Station (claims), Session -> Grid (`confirm`), Incident -> Grid/Session/Station (reads + the repair calls listed in [05 §7](../architecture/05-consistency-and-transactions.md)). Anything else needs a contract-change PR.

## 3. Cross-cutting rules (apply to every endpoint)

| Topic | Rule |
|---|---|
| Versioning | `/api/v1` in the path. Breaking change -> `/api/v2` alongside v1. See policy. |
| Content type | `application/json` (UTF-8); errors `application/problem+json` |
| IDs | UUID strings (lower-case, hyphenated) |
| Timestamps | ISO-8601 UTC with `Z`, millisecond precision max (`2026-11-13T09:00:00Z`) |
| Power / energy | kW / kWh as JSON numbers (decimal, max 3 fractional digits); field names end in `Kw` / `Kwh` |
| SoC | percent 0-100, field ends in `Percent` |
| Durations | integer **seconds**, field ends in `Sec` (`ttlSec`, `timeToRecoverSec`) |
| Pagination | `page` (0-based), `size` (default 20, max 200); response `{items, page, size, totalItems, totalPages}`; default sort by creation time ascending, stable |
| Correlation | `X-Correlation-Id` request/response header (UUID); generated if absent |
| Idempotency | `Idempotency-Key` (UUID) on client-facing creates; natural keys elsewhere ([05 §5](../architecture/05-consistency-and-transactions.md)) |
| Errors | RFC 9457 problem details + `code`, `correlationId`, `errors[]` ([error-handling.md](error-handling.md)) |
| Auth | none in the MVP ([ADR-0011](../decisions/0011-no-authentication-in-mvp.md)) |
| Naming | plural nouns for collections, `camelCase` JSON, verbs only for state-transition sub-resources (`/confirm`, `/cancel`) |
| Null handling | absent and `null` are equivalent for optional fields on input; outputs include documented nullable fields explicitly |

## 4. Worked example - request charging (full exchange)

```http
POST /api/v1/sessions HTTP/1.1
Idempotency-Key: 5b1f0c8e-1d57-4d3a-9d43-0a5f8f6c2b11
Content-Type: application/json

{ "vehicleId": "00001001-0000-4000-8000-000000001001", "stationId": "00002001-0000-4000-8000-000000002001",
  "initialSocPercent": 20, "targetSocPercent": 80, "departureAt": "2026-11-13T18:00:00Z" }
```
```http
HTTP/1.1 202 Accepted
Location: /api/v1/sessions/00003001-0000-4000-8000-000000003001
X-Correlation-Id: 0000c001-0000-4000-8000-00000000c001

{ "sessionId": "00003001-0000-4000-8000-000000003001", "vehicleId": "00001001-0000-4000-8000-000000001001",
  "status": "REQUESTED", "initialSocPercent": 20, "targetSocPercent": 80, "currentSocPercent": 20,
  "deliveredEnergyKwh": 0, "departureAt": "2026-11-13T18:00:00Z", "attempt": 1, "version": 0,
  "createdAt": "2026-11-13T09:00:00Z", "updatedAt": "2026-11-13T09:00:00Z" }
```

Capacity refusal from Grid:
```http
HTTP/1.1 409 Conflict
Content-Type: application/problem+json

{ "type": "urn:gridpulse:error:insufficient-capacity", "title": "Insufficient feeder capacity", "status": 409,
  "detail": "Requested 11.0 kW (min 3.7 kW) but only 2.1 kW available on feeder 00004001-...", "instance": "/api/v1/reservations",
  "code": "INSUFFICIENT_CAPACITY", "correlationId": "0000c001-0000-4000-8000-00000000c001", "timestamp": "2026-11-13T09:00:01Z" }
```

More examples per endpoint are embedded in each OpenAPI file (`example:` blocks). Event payload examples: [events/examples/](events/examples/).

## 5. Contract testing
- Each service owner runs the spec through `scripts/validate-contracts.py` (CI).
- Consumers develop against a mock generated from the provider's spec (Prism; see [parallel-workflow §5](../development/parallel-workflow.md)).
- Providers verify conformance with response-schema assertions in their MockMvc/WebTestClient integration tests (`tests/contract` hosts cross-service checks).
