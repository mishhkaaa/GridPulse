# Docker Compose

`docker-compose.yml` holds third-party infrastructure with profiles `infra` (postgres, redis, kafka, kafka-init) and `obs` (prometheus, tempo, grafana). Verified to start on 2026-11-13. An `apps` profile for the business services is task SH-09 (lead Person 2). Use `scripts/infra-up.sh` / `infra-down.sh` from the repo root; see [local-setup](../../docs/development/local-setup.md).
