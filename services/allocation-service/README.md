# Allocation Service

**Status: not implemented.** Owner: Person 1 (reviewer: Person 2). Port 8084. Database/role: allocation_db / gp_allocation. Tasks: P1-09 .. P1-12.

- Specification: [docs/services/allocation-service.md](../../docs/services/allocation-service.md)
- REST contract: [docs/contracts/openapi/allocation-service.yaml](../../docs/contracts/openapi/allocation-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=allocation-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).
