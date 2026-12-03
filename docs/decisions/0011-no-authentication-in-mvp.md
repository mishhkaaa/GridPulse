# ADR-0011: No authentication/authorization in the MVP

- Status: **Superseded by [ADR-0020](0020-gateway-jwt-authentication-and-kubernetes-deployment.md)** (2026-11-24; was Accepted 2026-11-13). Kept as history.
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
The project's learning goals are distributed consistency, resilience and observability; auth would consume time without supporting them.

## Decision
No authN/authZ. Documented assumptions and a path to JWT at the gateway ([08](../architecture/08-security-and-assumptions.md)). Secrets still kept out of Git.

## Alternatives considered
JWT/OIDC with Keycloak (a heavy extra service, 700+ MB RAM); static API key at the gateway (cheap stretch goal).

## Rationale
Scope control on a 10-12 week schedule.

## Consequences
Admin/fault-injection endpoints are open; the system must not be exposed beyond a trusted network.
