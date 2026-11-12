# ADR-0003: One PostgreSQL server, one database and role per service

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Need database-per-service isolation without the RAM cost of seven servers on a 16 GB laptop.

## Decision
A single PostgreSQL 17 container; init script creates `<svc>_db` owned by `gp_<svc>` with `REVOKE ALL ... FROM PUBLIC`. Each service has exactly one DataSource. Flyway per service.

## Alternatives considered
Seven Postgres containers (true isolation, ~3.5 GB RAM); schema-per-service in one DB (weaker boundary, shared role risk); H2 (not representative).

## Rationale
Role-level isolation is enforced by the database (verified: `gp_session` is denied on `grid_db`); one process to run.

## Consequences
Shared server resources: a noisy service could affect others in experiments (document in reports; Metering is the likely culprit). Logical, not physical, isolation.
