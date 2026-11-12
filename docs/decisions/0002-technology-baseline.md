# ADR-0002: Technology baseline and version policy

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Dependency versions must be mutually compatible and must not be invented. Verified on 2026-11-13 by querying Maven Central and Docker Hub.

## Decision
Language/runtime: Java 21 (`maven.compiler.release=21`; developers may run a newer JDK locally, CI uses 21). Spring Boot **4.0.9** (parent), Spring Cloud **2025.1.4** (BOM; its `spring-boot.version` is 4.0.9 - verified from the BOM POM), Spring Cloud Gateway starter `spring-cloud-starter-gateway-server-webflux` (BOM-managed, 5.0.4), `spring-cloud-starter-netflix-eureka-server|client` (BOM, 5.0.3), `spring-cloud-starter-circuitbreaker-resilience4j` (BOM-managed Resilience4j), `spring-boot-starter-kafka`, `spring-boot-starter-opentelemetry`, `spring-boot-starter-actuator`, Micrometer Prometheus registry; Testcontainers via the Boot BOM. Infrastructure images: `postgres:17.11-alpine`, `redis:8.6.8-alpine`, `apache/kafka:4.2.2`, `prom/prometheus:v3.15.1`, `grafana/grafana:13.0.13`, `grafana/tempo:2.10.10`. Do not add `-SNAPSHOT/RC` versions. Never pin a library version that a BOM manages.

## Alternatives considered
Spring Boot 3.x + Cloud 2024/2025.0: older and well documented but out of support sooner; Boot 4.1.x: newer but Spring Cloud 2025.1 targets 4.0.x; Java 25 as target: installed locally but the brief asks for 21 and CI/teaching material assume 21.

## Rationale
Known-compatible set chosen from the Cloud release train. Images are exact tags; compose was run against them.

## Consequences
**Not verified:** that every listed Spring artifact starts together in a running application (no application exists yet). First scaffolding task (SH-02) must build a hello-world service with Eureka+Kafka+OTel and record the outcome here. Boot 4 is new; expect blog/StackOverflow material for 3.x to be partly outdated. Local JDK is 25 and Maven is not installed (see local-setup).
