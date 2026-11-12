# libs

`gridpulse-platform` (to be created in SH-03 / P1-03 / P2-03): infrastructure-only shared code - **no domain model, no event DTOs** ([ADR-0012](../docs/decisions/0012-platform-starter-not-domain-library.md)).
- `web` package (Person 1): problem-details handler, correlation filter, idempotency-key support.
- `messaging` package (Person 2): transactional outbox + relay, idempotent consumer support, DLQ recoverer, trace-header propagation, schema assertions for tests.
Changes need review by the other developer.
