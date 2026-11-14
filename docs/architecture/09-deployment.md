# 09 - Deployment and Local Environment

## 1. Topology

```mermaid
flowchart TB
  subgraph Host["Developer laptop (16 GB)"]
    subgraph IDE["Processes run from IDE / mvn spring-boot:run / npm / python (dev default)"]
      GW[api-gateway :8080]
      EU[discovery-server :8761]
      V[vehicle :8081]
      S[station :8082]
      G[grid-capacity :8083]
      A[allocation :8084]
      CS[charging-session :8085]
      M[metering :8086]
      I[incident-recovery :8087]
      FE[frontend :5173]
      SIMP[simulator]
    end
    subgraph DC["Docker Compose (infrastructure/docker/docker-compose.yml)"]
      PG[(postgres :5432)]
      RD[(redis :6379)]
      KF{{kafka :9092}}
      PR[prometheus :9090]
      TE[tempo :3200 / OTLP 4318]
      GR[grafana :3000]
    end
  end
  GW & V & S & G & A & CS & M & I --> PG
  S & M --> RD
  GW & V & S & G & A & CS & M & I & SIMP --> KF
  PR -- scrape host.docker.internal --> GW & V & S & G & A & CS & M & I
  GW & V & S & G & A & CS & M & I --> TE
  GR --> PR & TE
```

Stages (same business architecture in each; only packaging differs):

| Stage | How | When |
|---|---|---|
| Dev (default) | Infra in Compose; services in IDE; run only the subset you need | daily |
| Full-stack Compose | `apps` profile currently contains the four Person 2 services, built from `target/*.jar`; Person 1's services, gateway and Eureka remain to be added | integration checkpoints, experiments, demo (task SH-09; partial) |
| Kubernetes (future) | each service is already a stateless 12-factor app with env-based config, health/readiness endpoints and graceful shutdown; Eureka would be replaced by Kubernetes DNS and the gateway by an Ingress. **Not built.** | out of scope |

## 2. Ports (fixed; do not reuse)

| Component | Port | Component | Port |
|---|---|---|---|
| API Gateway | 8080 | PostgreSQL | 5432 |
| Vehicle | 8081 | Redis | 6379 (host port configurable: `REDIS_PORT`) |
| Station | 8082 | Kafka (host listener) | 9092 |
| Grid Capacity | 8083 | Prometheus | 9090 |
| Allocation | 8084 | Grafana | 3000 |
| Charging Session | 8085 | Tempo query / OTLP-HTTP / OTLP-gRPC | 3200 / 4318 / 4317 |
| Metering | 8086 | Eureka | 8761 |
| Incident & Recovery | 8087 | Frontend (Vite) | 5173 |

## 3. Configuration conventions (all Spring services)
- `application.yml` (defaults, committed) + environment overrides (`SPRING_*`, `GP_*`) + optional git-ignored `application-local.yml`.
- Standard keys every service defines: `spring.application.name` (= directory name, used for Eureka and the `service` metric tag), `server.port` (table above), `spring.datasource.url=jdbc:postgresql://localhost:5432/<svc>_db`, user `gp_<svc>`, password from `GP_DB_PASSWORD`, `spring.kafka.bootstrap-servers=localhost:9092`, `eureka.client.service-url.defaultZone=http://localhost:8761/eureka`, `management.endpoints.web.exposure.include=health,info,prometheus`, `management.tracing.sampling.probability=1.0`, OTLP endpoint `http://localhost:4318/v1/traces`, `server.shutdown=graceful`.
- DB users: Station `gp_station`/`station_db`, Vehicle `gp_vehicle`/`vehicle_db`, Grid `gp_grid`/`grid_db`, Allocation `gp_allocation`/`allocation_db`, Session `gp_session`/`session_db`, Metering `gp_metering`/`metering_db`, Incident `gp_incident`/`incident_db`.
- Flyway migrations are per service; `spring.jpa.hibernate.ddl-auto=validate` (never `update`).

## 4. Resource budget (planning numbers for 16 GB; verify with `docker stats`)
Infra caps in compose: Postgres 512 MB, Redis 192 MB, Kafka 1 GB, Prometheus 512 MB, Tempo 512 MB, Grafana 384 MB ~ 3.1 GB. Nine JVMs x ~384 MB ~ 3.5 GB. IDE + browser + simulator + k6 ~ 4-5 GB. Total ~ 11-12 GB: tight but feasible; the `obs` profile and unneeded services should be off when not in use.

## 5. Verification status (honest)
Verified on 2026-11-13 on Windows 11 / Docker 29.2.0 (see [project-status](../progress/project-status.md)): `docker compose config` valid; `--profile infra` starts Postgres, Redis, Kafka; the Postgres init script created 7 databases/roles and role isolation is enforced; `kafka-init` created all 16 topics; `--profile obs` starts Prometheus (ready), Tempo (ready), Grafana (healthy, both datasources provisioned). **Not verified:** any Spring application (none exists), Prometheus scraping of services (targets are down by design), OTLP ingestion into Tempo, memory figures in §4.

Known local pitfall: port 6379 may already be taken by another project's Redis on the same machine; set `REDIS_PORT=6380` in `.env`.

## 6. Commands
See [local-setup](../development/local-setup.md).
