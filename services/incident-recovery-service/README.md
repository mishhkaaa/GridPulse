# Incident & Recovery Service

**Status: implemented and locally tested; real Person 1 integration remains pending.** Owner: Person 2 (reviewer: Person 1). Port 8087. Database/role: incident_db / gp_incident. Tasks: P2-10, P2-11, P2-12.

- Specification: [docs/services/incident-recovery-service.md](../../docs/services/incident-recovery-service.md)
- REST contract: [docs/contracts/openapi/incident-recovery-service.yaml](../../docs/contracts/openapi/incident-recovery-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=incident-recovery-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).

See the [Person 2 handoff](../../docs/development/person2-handoff.md) for configuration, commands and current verification, and [status](../../docs/progress/person2-status.md) for limitations and evidence.
