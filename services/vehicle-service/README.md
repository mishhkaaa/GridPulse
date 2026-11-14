# Vehicle Service

**Status: implemented and locally tested; real Person 1 integration remains pending.** Owner: Person 2 (reviewer: Person 1). Port 8081. Database/role: vehicle_db / gp_vehicle. Tasks: P2-01.

- Specification: [docs/services/vehicle-service.md](../../docs/services/vehicle-service.md)
- REST contract: [docs/contracts/openapi/vehicle-service.yaml](../../docs/contracts/openapi/vehicle-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=vehicle-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).

See the [Person 2 handoff](../../docs/development/person2-handoff.md) for configuration, commands and current verification, and [status](../../docs/progress/person2-status.md) for limitations and evidence.
