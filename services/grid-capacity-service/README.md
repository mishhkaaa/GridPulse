# Grid Capacity Service

**Status: not implemented.** Owner: Person 1 (reviewer: Person 2). Port 8083. Database/role: grid_db / gp_grid. Tasks: P1-01, P1-02, P1-04, P1-05.

- Specification: [docs/services/grid-capacity-service.md](../../docs/services/grid-capacity-service.md)
- REST contract: [docs/contracts/openapi/grid-capacity-service.yaml](../../docs/contracts/openapi/grid-capacity-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=grid-capacity-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).
