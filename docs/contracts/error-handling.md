# Error Handling Contract

Every non-2xx response from any GridPulse HTTP API uses **RFC 9457 problem details** (`application/problem+json`) with these extension members. Schema: `Problem` in [openapi/common.yaml](openapi/common.yaml). The implementation (exception handler + correlation filter) lives once in the `web` package of `libs/gridpulse-platform` (lead Person 1) so all services behave identically.

```json
{
  "type": "urn:gridpulse:error:invalid-state-transition",
  "title": "Invalid state transition",
  "status": 409,
  "detail": "Session 00003001-... is COMPLETED and cannot be cancelled",
  "instance": "/api/v1/sessions/00003001-0000-4000-8000-000000003001/cancel",
  "code": "INVALID_STATE_TRANSITION",
  "correlationId": "0000c001-0000-4000-8000-00000000c001",
  "timestamp": "2026-11-13T09:00:01Z",
  "errors": []
}
```

## Code catalogue (stable; clients switch on `code`, never on `detail`)

| `code` | HTTP | Meaning | Retry? |
|---|---|---|---|
| `VALIDATION_FAILED` | 400 | Body/param invalid; `errors[]` lists fields | no (fix request) |
| `MALFORMED_REQUEST` | 400 | Unparseable JSON, bad UUID/enum | no |
| `NOT_FOUND` | 404 | Resource does not exist | no |
| `CONFLICT` | 409 | Uniqueness / optimistic-lock / duplicate-open resource | maybe after re-read |
| `INVALID_STATE_TRANSITION` | 409 | Transition forbidden by state machine | no |
| `INSUFFICIENT_CAPACITY` | 409 | Grid cannot grant >= `minKw` | later (queue) |
| `RESERVATION_EXPIRED` | 409 | Confirm after TTL | new allocation attempt |
| `RESERVATION_RELEASED` | 409 | Confirm on a released reservation | new allocation attempt |
| `CHARGER_UNAVAILABLE` | 409 | Charger claimed/faulted/offline | try another charger |
| `IDEMPOTENCY_KEY_REUSED` | 422 | Same key, different body | no |
| `RATE_LIMITED` | 429 | Gateway limit (experiments) | yes, honour `Retry-After` |
| `DEPENDENCY_UNAVAILABLE` | 503 | Timeout / breaker open / downstream 5xx | yes, backoff |
| `INTERNAL_ERROR` | 500 | Unexpected; details only in logs | maybe |

## Rules
1. `detail` is human text and may change; `code` and `type` are contract.
2. Never leak stack traces, SQL, hostnames, or secrets. Log the exception with the `correlationId`.
3. 5xx caused by a dependency is always `503 DEPENDENCY_UNAVAILABLE` (never a bare 500) with `Retry-After`.
4. `POST` replays via idempotency return the original status code (201/202) with the original body; the second response also carries header `Idempotent-Replay: true`.
5. Validation errors report **all** field errors at once.
6. Event consumers do not return errors; failures follow retry -> DLQ ([03 §5](../architecture/03-communication-patterns.md)). DLQ records carry `x-dlq-reason`.
7. Domain "refusals" that are normal outcomes of the protocol (e.g. `INSUFFICIENT_CAPACITY`) are 409 with a domain code, never 500, and increment domain counters, not error counters.
