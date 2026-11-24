# Architecture Decision Records

An ADR records one significant, hard-to-reverse decision: **context, decision, alternatives, rationale, consequences**. Rules:

1. Any change to a contract, invariant, technology baseline or service boundary needs an ADR (or an amendment ADR) in the same PR.
2. ADRs are append-only: to change a decision, add a new ADR that supersedes the old one and set the old one's status to `Superseded by ADR-xxxx`.
3. File name `NNNN-short-slug.md`, next free number. Template: copy any existing ADR.
4. Decisions that cannot be made yet go to [open-decisions.md](open-decisions.md), not into a guessed ADR.

| ADR | Title |
|---|---|
| [0001](0001-monorepo-contract-first.md) | Monorepo with contract-first development |
| [0002](0002-technology-baseline.md) | Technology baseline and version policy |
| [0003](0003-one-postgres-server-database-per-service.md) | One PostgreSQL server, one database and role per service |
| [0004](0004-grid-capacity-row-lock-and-check.md) | Grid capacity: per-feeder row lock + counter + CHECK constraint |
| [0005](0005-hybrid-sync-async-communication.md) | Hybrid communication: three synchronous calls, everything else events |
| [0006](0006-at-least-once-idempotent-consumers.md) | Kafka at-least-once with idempotent consumers (no exactly-once claim) |
| [0007](0007-transactional-outbox-polling.md) | Transactional outbox with a polling publisher |
| [0008](0008-metering-on-plain-postgresql.md) | Metering on plain PostgreSQL with range partitioning |
| [0009](0009-telemetry-via-kafka-from-devices.md) | Telemetry enters via Kafka from simulated devices |
| [0010](0010-redis-scope.md) | Redis only for ephemeral, rebuildable state |
| [0011](0011-no-authentication-in-mvp.md) | No authentication/authorization in the MVP (**superseded by 0020**) |
| [0012](0012-platform-starter-not-domain-library.md) | Small platform library instead of a shared domain model |
| [0013](0013-topics-per-aggregate-stream.md) | One Kafka topic per aggregate stream, JSON without a schema registry |
| [0014](0014-curtailment-inside-grid-transaction.md) | Capacity curtailment executes inside the Grid transaction |
| [0015](0015-static-prometheus-direct-otlp.md) | Static Prometheus scrape config and direct OTLP export (no OTel Collector) |
| [0019](0019-align-person1-services-to-boot4-keep-jpa.md) | Align Person 1's services to Boot 4.0.9 and keep JPA |
| [0020](0020-gateway-jwt-authentication-and-kubernetes-deployment.md) | Gateway JWT authentication and Kubernetes (Minikube) deployment |

Human decisions still open: [open-decisions.md](open-decisions.md).
