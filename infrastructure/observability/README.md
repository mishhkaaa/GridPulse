# Observability configuration

`prometheus/prometheus.yml` (static scrape targets, ports from [09](../../docs/architecture/09-deployment.md)), `tempo/tempo.yaml` (OTLP receivers 4317/4318), `grafana/provisioning` (datasources, dashboard provider) and `grafana/dashboards` (JSON, to be added). Design: [07-observability.md](../../docs/architecture/07-observability.md).
