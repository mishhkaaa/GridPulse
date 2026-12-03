# GridPulse demo guide (15-20 minutes)

Audience: examiners and teammates who have not seen the system running. Every step below was written against commands that exist in this repository; the expected outcome after each step is what you should see. Before the audience arrives, run **section 0** once and keep the terminals open.

## 0. Preparation (5 min, before the demo)

```bash
cp .env.example .env                               # once; on this laptop also POSTGRES_PORT=5433 REDIS_PORT=6380
bash scripts/infra-up.sh all                       # PostgreSQL, Redis, Kafka + Prometheus, Tempo, Grafana
bash scripts/stack-up.sh --build --fast --gateway  # 7 services + Eureka + gateway (allow 2-3 min; Allocation boots last)
(cd simulator && python -m gridpulse_sim.control) &   # simulation control API on :8099
(cd frontend && npm ci && npm run dev) &              # control center on http://localhost:5173
```
Open four browser tabs: the control center (http://localhost:5173), Grafana (http://localhost:3000, dashboards folder *GridPulse*), Eureka (http://localhost:8761) and a terminal. Sanity check: `python tests/integration/real_gateway.py` prints all PASS.

## 1. Architecture in two minutes (terminal + Eureka tab)

Say: seven independently deployable services, only three synchronous calls (Allocation -> Grid *reserve*, Allocation -> Station *claim*, Session -> Grid *confirm*), everything else is Kafka events with a transactional outbox and idempotent consumers. The Eureka tab shows all services registered; the gateway on :8080 is the only entry point.
Show: `docs/architecture/01-system-overview.md` (diagram) and the Eureka page (8 instances UP).

## 2. Live EV charging through the UI (4 min)

1. **Simulation control** screen -> scenario `real-flow-gateway`, vehicles 2, speed 4 -> *Start simulation*. The table shows the run RUNNING.
2. **Overview**: tiles update every 2 s - registered vehicles, stations online, active sessions rising, allocated power.
3. **Charging sessions**: open a session. The *History* timeline shows `REQUESTED -> RESERVED -> CHARGING`, the *Allocation decisions* table shows the real decision (granted kW), progress bar advances.
4. **Charging stations**: a charger shows `OCCUPIED` by that session; **Grid management**: the feeder's *Allocated power* equals the sum of the active reservations (invariant INV-1).

## 3. Dynamic allocation under a capacity cut (2 min)

**Grid management** -> select the feeder -> new capacity below the committed power -> the amber note explains the curtailment before you apply it -> *Apply capacity change*. The success banner reports what the **server** did (reservations reduced / released). In **Charging sessions** a released session goes back to `WAITING` and is re-allocated when capacity returns (set it back with reason `RESTORED`).

## 4. Kafka events and a distributed trace (3 min)

```bash
python tests/integration/real_trace.py             # starts a session with a known trace id, then asks Tempo for it
```
It prints the services that contributed spans to **one** trace (gateway, Session, Allocation, Grid, Station, Metering, Incident) including Kafka consumer spans. Copy the printed trace id into **System health -> Trace lookup** to open it in Grafana Explore. For the event side: `docs/contracts/event-catalog.md` and `python tests/integration/real_flow.py` validates every Kafka event of a run against its JSON Schema.

## 5. Grafana (2 min)

Dashboards *1 System overview*, *2 Kafka and event processing*, *3 EV charging and grid allocation*, *4 Resilience and recovery*. Point out: p95 latency, consumer lag returning to ~0, allocated vs capacity kW, outbox backlog, circuit-breaker state. All panels use real metrics (`python scripts/validate-dashboards.py` proves every query runs).

## 6. Load spike (2 min)

```bash
python tests/performance/load.py fixture --vehicles 300 --stations 15 --chargers 4     # once, before the demo
python tests/performance/load.py spike --base 2 --peak 15 --base-sec 20 --peak-sec 15 --recover-sec 40
```
Watch dashboard 2 while it runs: request rate jumps, Kafka lag and the Allocation queue grow, then drain. The script prints latency percentiles per phase and how long the pipeline needed to catch up. `python tests/performance/load.py cleanup` cancels the demo sessions.

## 7. Service failure and recovery (3 min)

```bash
python tests/chaos/chaos.py run grid-kill --p1-real --confirm-destructive     # ~6 min; or: station-kill / burst-restart
```
It kills the real Grid service (SIGKILL) during allocation, restarts it, and afterwards proves from the **databases** that nothing was lost or duplicated. During the outage the UI keeps working for everything else and affected requests get a controlled `503` problem+json from the gateway (the **System health** screen shows the service DOWN). For a faster live variant, kill one jar yourself (`bash scripts/stack-down.sh` stops all; the chaos tool only touches the named service) and bring it back with `bash scripts/stack-up.sh --fast --gateway`.

## 8. Consistency verification (1 min)

```bash
python - <<'EOF'
import sys; sys.path.insert(0, "tests/consistency/recovery")
import checks as C
for r in C.real_suite(C.Env(p1_is_stub=False)): print(f"[{r.status}] {r.name} - {r.detail}")
EOF
```
INV-1..9 plus "terminal sessions release their reservation and claim", read straight from the authoritative PostgreSQL databases. Any FAIL is a defect.

## Closing (30 s)

What is verified and what is not (honestly): see [PROJECT-COMPLETION-REPORT.md](PROJECT-COMPLETION-REPORT.md) section "Limitations" and the acceptance matrix. This is a simulation; the performance numbers describe one laptop.

## If something goes wrong during the demo

| Symptom | Fix |
|---|---|
| UI shows a red banner "could not be reached" | gateway down: `bash scripts/stack-up.sh --fast --gateway` |
| Simulation page says to start the control API | `cd simulator && python -m gridpulse_sim.control` |
| Stations all OFFLINE / sessions PAUSED | no heartbeats are arriving (no simulator run): that is the failure detector working; start a run |
| Allocation not yet UP | first boot takes ~2 min on a small machine; check `.run/logs/allocation-service.log` |
