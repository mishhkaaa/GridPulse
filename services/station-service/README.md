# Station Service

**Status: not implemented.** Owner: Person 2 (reviewer: Person 1). Port 8082. Database/role: station_db / gp_station (+Redis). Tasks: P2-02, P2-04.

- Specification: [docs/services/station-service.md](../../docs/services/station-service.md)
- REST contract: [docs/contracts/openapi/station-service.yaml](../../docs/contracts/openapi/station-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=station-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).
