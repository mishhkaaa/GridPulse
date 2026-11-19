#!/usr/bin/env python3
"""Generates the four required Grafana dashboards into infrastructure/observability/grafana/dashboards/.

Every PromQL expression below uses a metric that a GridPulse service really exports; `scripts/validate-dashboards.py` runs each one against a live
Prometheus and records which return data (the dashboards must never reference invented metric names).

    python scripts/dev/gen_dashboards.py
"""
from __future__ import annotations

import json
from pathlib import Path

OUT = Path(__file__).resolve().parents[2] / "infrastructure/observability/grafana/dashboards"
DS = {"type": "prometheus", "uid": "prometheus"}
APPS = 'job=~"gridpulse-services|gridpulse-infra-apps"'


class Dash:
    def __init__(self, uid: str, title: str, description: str):
        self.uid, self.title, self.description = uid, title, description
        self.panels: list[dict] = []
        self._x = 0
        self._y = 0
        self._rowh = 0

    def _place(self, w: int, h: int) -> dict:
        if self._x + w > 24:
            self._x, self._y, self._rowh = 0, self._y + self._rowh, 0
        pos = {"h": h, "w": w, "x": self._x, "y": self._y}
        self._x += w
        self._rowh = max(self._rowh, h)
        return pos

    def panel(self, title: str, targets: list[tuple[str, str]], kind: str = "timeseries", unit: str = "short", w: int = 12, h: int = 8,
              desc: str = "", thresholds: list | None = None, minv=None, maxv=None) -> "Dash":
        pid = len(self.panels) + 1
        defaults: dict = {"unit": unit}
        if minv is not None:
            defaults["min"] = minv
        if maxv is not None:
            defaults["max"] = maxv
        if thresholds:
            defaults["thresholds"] = {"mode": "absolute", "steps": thresholds}
        p = {"id": pid, "title": title, "type": kind, "datasource": DS, "gridPos": self._place(w, h), "description": desc,
             "targets": [{"refId": chr(65 + i), "expr": e, "legendFormat": legend, "datasource": DS} for i, (e, legend) in enumerate(targets)],
             "fieldConfig": {"defaults": defaults, "overrides": []}}
        if kind == "stat":
            p["options"] = {"reduceOptions": {"calcs": ["lastNotNull"]}, "colorMode": "value", "graphMode": "area"}
        self.panels.append(p)
        return self

    def write(self) -> None:
        d = {"uid": self.uid, "title": self.title, "description": self.description, "schemaVersion": 39, "version": 1, "tags": ["gridpulse"],
             "timezone": "browser", "refresh": "10s", "time": {"from": "now-30m", "to": "now"}, "panels": self.panels,
             "annotations": {"list": [{"name": "Chaos events", "enable": True, "hide": False, "iconColor": "rgba(255, 120, 40, 1)",
                                       "datasource": {"type": "grafana", "uid": "-- Grafana --"}, "target": {"limit": 100, "matchAny": False, "tags": ["gridpulse-chaos"], "type": "tags"}, "type": "tags"}]}}
        (OUT / f"{self.uid}.json").write_text(json.dumps(d, indent=2) + "\n", encoding="utf-8")


GREEN_RED = [{"color": "red", "value": None}, {"color": "green", "value": 1}]
RED_ABOVE = lambda v: [{"color": "green", "value": None}, {"color": "red", "value": v}]  # noqa: E731


def system_overview() -> Dash:
    d = Dash("gp-system-overview", "GridPulse 1 - System Overview", "Availability, throughput, latency, errors, CPU, memory and restarts of every service.")
    d.panel("Service availability (1 = up)", [(f"up{{{APPS}}}", "{{service}}")], "stat", thresholds=GREEN_RED, w=24, h=5, minv=0, maxv=1)
    d.panel("Request throughput (req/s)", [("sum by (service) (rate(http_server_requests_seconds_count[1m]))", "{{service}}")], unit="reqps")
    d.panel("Latency p50 / p95 / p99 (all services)", [
        ('histogram_quantile(0.50, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))', "p50"),
        ('histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))', "p95"),
        ('histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))', "p99")], unit="s")
    d.panel("Latency p95 by service", [('histogram_quantile(0.95, sum by (le, service) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))', "{{service}}")], unit="s")
    d.panel("Error rate (5xx share of requests)", [('sum by (service) (rate(http_server_requests_seconds_count{status=~"5.."}[1m])) / sum by (service) (rate(http_server_requests_seconds_count[1m]))', "{{service}}")],
            unit="percentunit", minv=0)
    d.panel("Gateway requests by outcome (req/s)", [("sum by (outcome) (rate(spring_cloud_gateway_requests_seconds_count[1m]))", "{{outcome}}")], unit="reqps")
    d.panel("CPU utilisation (process)", [("process_cpu_usage", "{{service}}")], unit="percentunit", minv=0, maxv=1)
    d.panel("JVM heap used", [('sum by (service) (jvm_memory_used_bytes{area="heap"})', "{{service}}")], unit="bytes")
    d.panel("Service restarts (last hour)", [("changes(process_start_time_seconds[1h])", "{{service}}")], "stat", thresholds=RED_ABOVE(1), w=24, h=5)
    return d


def kafka_events() -> Dash:
    d = Dash("gp-kafka-processing", "GridPulse 2 - Kafka and Event Processing", "Publish/consume rates, consumer lag, processing latency, duplicates, retries, dead letters and outbox backlog.")
    d.panel("Events published (outbox relay, per second)", [("sum by (service) (rate(gridpulse_outbox_published_total[1m]))", "{{service}}")], unit="ops")
    d.panel("Events consumed (listener invocations, per second)", [("sum by (service) (rate(spring_kafka_listener_seconds_count[1m]))", "{{service}}")], unit="ops")
    d.panel("Consumer lag (max records behind)", [("max by (service) (kafka_consumer_fetch_manager_records_lag_max)", "{{service}}")], desc="Per consumer group member; should return to ~0 after every burst.")
    d.panel("Processing latency (mean per listener invocation)", [("sum by (service) (rate(spring_kafka_listener_seconds_sum[1m])) / sum by (service) (rate(spring_kafka_listener_seconds_count[1m]))", "{{service}}")], unit="s")
    d.panel("Event processing p95 (Person 2 services)", [("histogram_quantile(0.95, sum by (le, service) (rate(gridpulse_event_processing_seconds_bucket[1m])))", "{{service}}")], unit="s")
    d.panel("Duplicate events detected (per second)", [("sum by (service) (rate(gridpulse_events_duplicate_total[1m]))", "{{service}}")], unit="ops",
            desc="Idempotent consumers ignored these redeliveries (INV-8); a nonzero rate after a replay/chaos run is expected, state must not change.")
    d.panel("Retry attempts (Resilience4j, per second)", [('sum by (service, name) (rate(resilience4j_retry_calls_total{kind=~".*with_retry"}[1m]))', "{{service}} {{name}}")], unit="ops",
            desc="Calls that needed at least one retry (REST clients). Kafka listener retries are bounded (3) and end in the DLQ.")
    d.panel("Dead letters (published to <topic>.dlq)", [("sum by (service, topic) (gridpulse_dlq_messages_total)", "{{service}} {{topic}}")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Unreplayed dead letters (Incident service view)", [("sum by (topic) (gridpulse_dlq_unreplayed)", "{{topic}}")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Outbox backlog (pending events)", [("sum by (service) (gridpulse_outbox_pending)", "{{service}}")])
    d.panel("Oldest unpublished outbox event (s)", [("max by (service) (gridpulse_outbox_oldest_age_seconds)", "{{service}}")], unit="s")
    d.panel("Outbox publish failures", [("sum by (service) (increase(gridpulse_outbox_publish_failures_total[5m]))", "{{service}}")])
    return d


def ev_grid() -> Dash:
    d = Dash("gp-ev-grid", "GridPulse 3 - EV Charging and Grid Allocation", "Sessions, requests, feeder capacity vs committed power, allocation outcomes and invariant violations.")
    d.panel("Active charging sessions by status", [("sum by (status) (gridpulse_sessions_active)", "{{status}}")], "timeseries", desc="REQUESTED/RESERVED/CHARGING/PAUSED are open; COMPLETED/FAILED/CANCELLED are terminal counts.")
    d.panel("Charging requests per second", [("sum(rate(gridpulse_charging_requests_total[1m]))", "requests/s")], unit="ops")
    d.panel("Grid capacity (kW)", [("sum by (feeder) (gridpulse_feeder_capacity_kw)", "{{feeder}}")], unit="kwatt")
    d.panel("Allocated (reserved) power (kW)", [("sum by (feeder) (gridpulse_feeder_reserved_kw)", "{{feeder}}")], unit="kwatt", desc="INV-1: this never exceeds capacity.")
    d.panel("Available power (kW)", [("sum by (feeder) (gridpulse_feeder_available_kw)", "{{feeder}}")], unit="kwatt")
    d.panel("Feeder utilisation", [("sum by (feeder) (gridpulse_feeder_reserved_kw) / sum by (feeder) (gridpulse_feeder_capacity_kw)", "{{feeder}}")], unit="percentunit", minv=0, maxv=1)
    d.panel("Allocation outcomes (per second)", [("sum by (outcome) (rate(gridpulse_allocations_total[1m]))", "{{outcome}}")], unit="ops")
    d.panel("Allocation acceptance rate (5 min)", [('sum(increase(gridpulse_allocations_total{outcome="CREATED"}[5m])) / sum(increase(gridpulse_allocations_total[5m]))', "accepted")], "stat", unit="percentunit", minv=0, maxv=1)
    d.panel("Allocation rejection rate (5 min)", [('sum(increase(gridpulse_allocations_total{outcome=~"REJECTED.*"}[5m])) / sum(increase(gridpulse_allocations_total[5m]))', "rejected")], "stat", unit="percentunit", minv=0, maxv=1)
    d.panel("Capacity violations (must stay 0)", [("sum(gridpulse_capacity_violations_total)", "violations")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Charging completions (per minute)", [('sum(increase(gridpulse_session_transitions_total{to="COMPLETED"}[1m]))', "completed")])
    d.panel("Allocation queue size", [("sum(gridpulse_allocation_queue_size)", "waiting")])
    d.panel("Reservation operations (per second)", [("sum by (op, result) (rate(gridpulse_reservation_operations_total[1m]))", "{{op}} {{result}}")], unit="ops")
    d.panel("Reservation lock wait (mean, s)", [("rate(gridpulse_reservation_lock_wait_seconds_sum[1m]) / rate(gridpulse_reservation_lock_wait_seconds_count[1m])", "feeder lock")], unit="s")
    return d


def resilience() -> Dash:
    d = Dash("gp-resilience-recovery", "GridPulse 4 - Resilience and Recovery", "Incidents, service failures, recovery time, circuit breakers, retries, failed recoveries and reconciliation.")
    d.panel("Active incidents by type", [("sum by (type) (gridpulse_incidents_open)", "{{type}}")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Incidents opened (per hour)", [("sum by (type) (increase(gridpulse_incidents_total[1h]))", "{{type}}")])
    d.panel("Service failures (targets down)", [(f"count(up{{{APPS}}} == 0) or vector(0)", "down")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Recovery duration p95 (incident open -> resolved)", [("histogram_quantile(0.95, sum by (le) (rate(gridpulse_incident_recovery_seconds_bucket[1h])))", "p95")], unit="s",
            desc="Series appears after the first incident has been resolved (the timer is registered lazily).")
    d.panel("Circuit breaker OPEN (1 = open)", [('max by (service, name) (resilience4j_circuitbreaker_state{state="open"})', "{{service}} {{name}}")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Circuit breaker failure rate (%)", [("max by (service, name) (resilience4j_circuitbreaker_failure_rate)", "{{service}} {{name}}")])
    d.panel("Calls rejected by an open breaker (per second)", [("sum by (service, name) (rate(resilience4j_circuitbreaker_not_permitted_calls_total[1m]))", "{{service}} {{name}}")], unit="ops")
    d.panel("Retry attempts (per second)", [('sum by (service, name) (rate(resilience4j_retry_calls_total{kind=~".*with_retry"}[1m]))', "{{service}} {{name}}")], unit="ops")
    d.panel("Failed recoveries (incidents escalated)", [("sum(gridpulse_incidents_escalated_total)", "escalated")], "stat", thresholds=RED_ABOVE(1))
    d.panel("Reconciliation runs", [("sum by (status) (increase(gridpulse_reconciliation_runs_total[1h]))", "{{status}}")])
    d.panel("Stations by status", [("sum by (status) (gridpulse_stations)", "{{status}}")])
    d.panel("Chargers by status", [("sum by (status) (gridpulse_chargers)", "{{status}}")])
    return d


if __name__ == "__main__":
    for make in (system_overview, kafka_events, ev_grid, resilience):
        dash = make()
        dash.write()
        print("wrote", dash.uid, f"({len(dash.panels)} panels)")
