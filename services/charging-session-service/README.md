# Charging Session Service

**Status: not implemented.** Owner: Person 1 (reviewer: Person 2). Port 8085. Database/role: session_db / gp_session. Tasks: P1-06 .. P1-08.

- Specification: [docs/services/charging-session-service.md](../../docs/services/charging-session-service.md)
- REST contract: [docs/contracts/openapi/charging-session-service.yaml](../../docs/contracts/openapi/charging-session-service.yaml)
- Events: [docs/contracts/event-catalog.md](../../docs/contracts/event-catalog.md)
- Rules: independent Maven project (`spring.application.name=charging-session-service`), one DataSource, Flyway migrations in `src/main/resources/db/migration`, no imports from other services, configuration conventions in [09-deployment.md](../../docs/architecture/09-deployment.md#3-configuration-conventions-all-spring-services).
