# ADR-0019: Align Person 1's services to the approved baseline (Boot 4.0.9) and keep JPA

- Status: **Accepted** (2026-11-18, integration sprint 1). Proposed by the integration engineer; Person 1 and Person 2 should confirm at the next sync (see [open-decisions](open-decisions.md) OD-15).
- Supersedes nothing; implements [ADR-0002](0002-technology-baseline.md).

## Context

After the two branches were merged, the repository held two dependency universes:

| | Person 2 services + libs | Person 1 services (as delivered) |
|---|---|---|
| Spring Boot | 4.0.9 | 3.4.1 |
| Spring Cloud | 2025.1.4 | 2023.0.3 |
| Testcontainers | 2.0.5 | 1.20.4 |
| Persistence | JDBC (`JdbcClient`) + Flyway | Spring Data JPA + Flyway |
| Resilience4j | programmatic (`resilience4j-circuitbreaker`) | annotations via `resilience4j-spring-boot3` |
| Build | root `pom.xml` aggregator + wrapper | each service alone; **not** in the root build |

Facts established on 2026-11-18 (each command was run):

1. **Boot 4.0.9 exists.** `spring-boot-starter-parent-4.0.9.pom` answers HTTP 200 on Maven Central and four services already run on it. Person 1's note that it "does not exist" is incorrect.
2. **Person 1's Testcontainers 1.20.4 cannot talk to the installed Docker Engine 29.x** (`BadRequestException: Status 400` from the Docker API; "Could not find a valid Docker environment"). Their Grid and Session integration suites therefore **could not run on this machine at all**, which is why they had never been executed.
3. `resilience4j-spring-boot3` refuses to start under Boot 4 (`IncompatibleSpringBootVersionException`), but `resilience4j-spring-boot4` 2.4.0 exists on Maven Central.
4. All three Person 1 services compiled unchanged at 3.4.1 (`./mvnw -f services/<svc>/pom.xml compile`, exit 0), so a first joint run on independent builds was technically possible: the two halves interact only through HTTP and Kafka JSON.

## Decision

Migrate the three Person 1 services to **Spring Boot 4.0.9, Spring Cloud 2025.1.4, Testcontainers 2.0.5 and `resilience4j-spring-boot4` 2.4.0, keeping Spring Data JPA/Hibernate**, and add all three to the root Maven aggregator so that `./mvnw package` builds all seven services together.

JPA is **not** replaced by JDBC. ADR-0016 (JDBC) remains specific to Person 2's services; the persistence technology is a per-service choice as long as the database-per-service and contract rules hold.

Migration was done one service at a time, with the tests re-run after each (Grid first as the probe).

Code changes required (complete list):
- `pom.xml` of the three services rewritten for Boot 4 starters (`spring-boot-starter-webmvc`, `-data-jpa`, `-flyway`, `-kafka`, `-validation`, `-actuator`, `-restclient`, `-aspectj`), original POMs kept in `.run/` locally only.
- `KafkaProperties` moved to `org.springframework.boot.kafka.autoconfigure`; `buildConsumerProperties()` lost its argument (3 `KafkaConfig` classes).
- Kafka producer `delivery.timeout.ms: 30000` violated Kafka 4's `delivery >= request.timeout + linger` rule; now `request.timeout.ms=15000`, `delivery.timeout.ms=60000`.
- `eureka.client.enabled=${EUREKA_ENABLED:false}` because no Eureka server exists yet (SH-04).
- Test dependencies moved to Testcontainers 2 artifact names.
- Application and domain behaviour were not changed by the migration itself. Defects found while running the migrated services are listed in [integration-sprint-1](../progress/integration-sprint-1.md).

## Alternatives considered

1. **Keep Person 1 on Boot 3.4.1 with independent builds for the first joint run.** Rejected: their integration tests cannot run against Docker 29 without upgrading Testcontainers anyway; the two stacks cannot share `libs/gridpulse-platform` or the root build; every later change (CI, library reuse, observability starters) would be done twice; and ADR-0002 would have to be amended to a stack that is already out of support sooner.
2. **Move Person 1 to JDBC for consistency.** Rejected by the project requirements: persistence technology is not a reason to rewrite working domain code.
3. **Downgrade Person 2 to Boot 3.5.x.** Rejected: contradicts ADR-0002 and discards verified work (100+ Java and 50+ Python tests).

## Consequences

- One build, one dependency set, one Docker/Testcontainers behaviour: `./mvnw -B package` produces all seven jars (verified, exit 0).
- Person 1's code still uses the **Jackson 2** `ObjectMapper` API (`com.fasterxml.jackson.databind`). It runs correctly under Boot 4 (Grid, Session and Allocation produce valid events), but Boot 4's default is Jackson 3; the source of the Jackson 2 bean was not investigated. Follow-up: move to Jackson 3 when convenient.
- `resilience4j-spring-boot4` is annotation-compatible, so Person 1's `@CircuitBreaker`/`@Retry` code is unchanged; the circuit-breaker runtime behaviour was exercised only indirectly (see sprint report).
- The Person 1 handoff commands (hard-coded Maven 3.9.9 paths, `mvn`) are obsolete; use `./mvnw` and `scripts/stack-up.sh`.
- Hibernate was upgraded implicitly (Boot 4 ships Hibernate 7); the three outbox entities needed a `@ColumnTransformer` for `jsonb` binding (a pre-existing defect, not caused by the upgrade).
