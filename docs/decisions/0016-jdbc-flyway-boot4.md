# ADR-0016: JDBC, Flyway and Boot 4 implementation baseline

- Status: Accepted for the Person 2 implementation; shared components remain subject to owner review.
- Date: 2026-11-14

## Context and decision
The four Person 2 services use Spring JDBC `JdbcClient` and Flyway rather than Spring Data JPA. Explicit PostgreSQL statements express concurrency-sensitive `ON CONFLICT`, partial unique indexes, and `RETURNING`, while keeping schema migrations visible. This preserves the service-owned database and transaction boundaries.

## Consequences
SQL and mappings are maintained explicitly and require PostgreSQL-aware tests. The implementation targets Java 21, and the local JDK 25 builds with `--release 21`. Spring Boot 4 uses Jackson 3 databind packages and modular starters; Testcontainers 2 uses its PostgreSQL and Kafka modules. Eureka client dependencies are present but registration is disabled by default and remains unverified against a server.
