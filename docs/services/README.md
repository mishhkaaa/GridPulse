# Service Documentation

One document per business microservice. Each follows the same structure: purpose, responsibilities, non-responsibilities, independence/monolith note, owned data, REST, events, dependencies, failures and recovery, idempotency, security, metrics, health, tests, Definition of Done.

| Service | Owner | Doc | Port |
|---|---|---|---|
| Vehicle | Person 2 | [vehicle-service.md](vehicle-service.md) | 8081 |
| Station | Person 2 | [station-service.md](station-service.md) | 8082 |
| Grid Capacity | Person 1 | [grid-capacity-service.md](grid-capacity-service.md) | 8083 |
| Allocation | Person 1 | [allocation-service.md](allocation-service.md) | 8084 |
| Charging Session | Person 1 | [charging-session-service.md](charging-session-service.md) | 8085 |
| Metering | Person 2 | [metering-service.md](metering-service.md) | 8086 |
| Incident & Recovery | Person 2 | [incident-recovery-service.md](incident-recovery-service.md) | 8087 |

Infrastructure applications (specified in [02](../architecture/02-service-boundaries.md) / [09](../architecture/09-deployment.md)): API Gateway (:8080) - routes in [api-catalog §1](../contracts/api-catalog.md); Discovery Server (:8761).

These documents describe **intended** behaviour. Implementation status lives in [progress/](../progress/project-status.md).
