# ADR-0001: Monorepo with contract-first development

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Two developers build seven services plus infrastructure in parallel. Integration breakage from silent contract drift is the main schedule risk.

## Decision
One Git repository (monorepo). Contracts (OpenAPI, JSON Schemas, topic list) live in `docs/contracts` and `infrastructure/kafka` and change only through reviewed PRs ([policy](../contracts/contract-change-policy.md)). Services are independent Maven projects (no parent multi-module build coupling beyond optional BOM); there is no shared domain-model library.

## Alternatives considered
Polyrepo (one repo per service): isolates history but multiplies CI/PR overhead for a 2-person team and makes cross-cutting changes painful. Shared domain-model JAR: fastest to start, but couples every service to one release and hides contract changes in code.

## Rationale
A single PR can change a contract and be reviewed once; atomic cross-service documentation updates; simple onboarding. Contracts, not classes, are the integration surface.

## Consequences
Repository grows; CI must path-filter per service; discipline needed so a service does not import another's code (ArchUnit/review). Small cost of duplicated DTOs, accepted.
