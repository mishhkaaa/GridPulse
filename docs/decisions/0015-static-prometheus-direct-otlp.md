# ADR-0015: Static Prometheus scrape config and direct OTLP export (no OTel Collector)

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
RAM budget and simplicity on a developer laptop.

## Decision
Prometheus scrapes fixed host ports; services export traces straight to Tempo OTLP/HTTP :4318. No Collector, no Loki, no Eureka-based service discovery for Prometheus.

## Alternatives considered
OTel Collector (flexible pipelines, more RAM and config); Prometheus Eureka SD (needs extra wiring).

## Rationale
Fewer moving parts; verified that Prometheus, Tempo and Grafana start and datasources provision.

## Consequences
Adding services means editing `prometheus.yml`; logs are not centralised. Both are easy to change later.
