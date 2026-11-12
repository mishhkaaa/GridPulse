# Grafana dashboards (JSON, provisioned from this folder)

No dashboards exist yet - they are built against real metrics, never mocked. Planned set, owners and metric names are in
[docs/architecture/07-observability.md](../../../../docs/architecture/07-observability.md). Export a dashboard from Grafana
(Share -> Export -> "Export for sharing externally") and commit the JSON here, one file per dashboard:

| File | Owner | Task |
|---|---|---|
| `gp-platform-health.json` | Person 1 | SH-06 |
| `gp-allocation-grid.json` | Person 1 | P1-15 |
| `gp-kafka-events.json` | Person 2 | P2-14 |
| `gp-resilience-chaos.json` | Person 2 | P2-18 |
