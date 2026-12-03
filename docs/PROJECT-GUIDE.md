# GridPulse: the complete project guide

*As of 2026-12-03. Written from the repository at `main` commit `b62c080`, from the project's own architecture documents, and from what was actually executed and measured during the build. Where something was not verified, this guide says so.*

**Who this is for.** Anyone who wants to understand GridPulse from the top down: what problem it solves, how the pieces fit, why they were built that way, how to run it, what was tested, what broke along the way, and what is still open. It is long on purpose. Read section 1 and 2 for the picture, section 4 for the story of one charging session, and jump to the rest as needed.

## Table of contents

1. What GridPulse is
2. Architecture at a glance
3. Technology stack and versions
4. A charging session from start to finish
5. Service-by-service deep dive
6. Gateway and Eureka
7. Communication: REST, Kafka, outbox, idempotency, dead letters
8. Data architecture
9. Consistency: invariants, the reservation protocol, reconciliation
10. Resilience and recovery
11. Security
12. Observability
13. The React control center and the Python simulator
14. Deployment: Docker Compose and Kubernetes (Minikube)
15. Testing and verification
16. Experiments and performance
17. The story of the build, and lessons learned
18. Decisions, repository map, ownership, workflow
19. Known limitations and what is not verified
20. Operating it, and a glossary

---

## 1. What GridPulse is

GridPulse is a simulated electric-vehicle charging platform that decides, in real time, how much power each car may draw from a shared electricity feeder, built as seven cooperating microservices to show how a distributed system stays correct when parts of it fail.

**The problem it models.** A feeder (think: one transformer feeding a car park) can deliver a fixed number of kilowatts. Many cars ask to charge at once, each with a different battery, a different departure time and a different priority. Something must decide who charges now, at what power, who waits, and what happens when the feeder is suddenly derated or a service crashes halfway through a decision. The hard rule: **committed power must never exceed the feeder's capacity**, even under concurrency and failure.

**What it is, and is not.**

- It *is* a teaching and demonstration system: seven independently deployable services, an event backbone (Kafka), a gateway with authentication, a React control center, a Python simulator that plays the cars and the chargers, observability, and a Kubernetes deployment.
- It is *not* a real grid controller. No real hardware, no real vehicles, no personal data: registration numbers are fictitious and time can run faster than the wall clock.

**Academic goals.** Demonstrate microservices (own data, own deployment), Kafka-based event-driven design, resilience, observability, and six reproducible experiments: load, spike, stress, soak, chaos, and recovery/consistency. A later, mandatory layer was the official lab rubric (20 marks): deployment on Minikube (5), database per service (4), cross-service communication (4), resilience (4), security at the gateway (3).

**Where it stands today (2026-12-03).**

| Item | State |
|---|---|
| Code | Merged into `main` as commit `b62c080` ("Merge GridPulse final implementation"); 29 feature commits, 416 files |
| Services | 7 business services + API gateway + Eureka discovery server + React control center + Python simulator |
| Running | Live on Minikube (Kubernetes v1.37.0), 13 Deployments plus Tempo |
| Rubric | All five criteria demonstrated with evidence files (see section 15) |
| Not verified | GitHub Actions never observed; six-hour soak not run; benchmark numbers predate authentication; Grafana not re-validated on Kubernetes |

Two developers share the work. Person 1 owns Grid Capacity, Allocation, Charging Session, the gateway, the React app and CI. Person 2 owns Vehicle, Station, Metering, Incident and Recovery, the simulator, the messaging library, Compose and the chaos tooling.

---

## 2. Architecture at a glance

GridPulse is seven business services behind one gateway, talking mostly through Kafka events and through only three synchronous REST calls, each service owning its own database.

![GridPulse architecture: clients, gateway, seven services, Kafka, data and observability inside Kubernetes](architecture/gridpulse-architecture.svg)

*The full picture (SVG, with a PNG copy next to it). Orange arrows are the only three synchronous calls; dashed teal arrows are Kafka events. A plain-text version follows.*


```
                    +-------------------+      +----------------------+
  Browser --------> | React control     |      | Python simulator     |
                    | center (5173)     |      | (cars + chargers)    |
                    +---------+---------+      +-----+-----------+----+
                              | HTTP                  | HTTP      | telemetry
                              v                       v           v
                    +-------------------------------------+   +---------+
                    | API Gateway :8080  (JWT, rate limit, |   |  Kafka  |
                    | circuit breakers, routing via Eureka)|   | (KRaft) |
                    +--+------+------+------+------+---+---+   +----+----+
                       |      |      |      |      |   |            ^
          +------------+  +---+--+ +-+----+ ++-----+ +-+----+ +-----+---+ +----------+
          | Vehicle    |  |Station| | Grid  | |Alloc.| |Session| |Metering | |Incident &|
          | :8081      |  | :8082 | |:8083  | |:8084 | | :8085 | | :8086   | |Recovery  |
          +-----+------+  +---+---+ +---+---+ +--+---+ +---+---+ +----+----+ | :8087    |
                |             |         |        |         |          |      +----+-----+
                v             v         v        v         v          v           v
            vehicle_db   station_db  grid_db  alloc_db  session_db  metering_db  incident_db
                      (one PostgreSQL server, seven databases, seven roles)

  Synchronous REST between services (only three):
    Allocation -> Station   claim a charger
    Allocation -> Grid      reserve capacity
    Session    -> Grid      confirm the reservation
  Everything else travels as Kafka events (transactional outbox, idempotent consumers).
```

**The layers, top to bottom.**

- **Clients:** the React control center (port 5173 locally), the Python simulator (plays the vehicles and the charger hardware), and test or load tools. All HTTP goes through the gateway; telemetry goes straight into Kafka.
- **Edge:** the API Gateway (Spring Cloud Gateway, port 8080, management port 8090) authenticates every request, rate-limits, routes by path through Eureka, and wraps each service in a circuit breaker. Eureka (port 8761) is the service registry.
- **Business services (ports 8081 to 8087):** Vehicle, Station, Grid Capacity, Allocation, Charging Session, Metering, Incident and Recovery.
- **Data and messaging:** one PostgreSQL 17 server hosting seven databases (one per service), Redis for ephemeral state only, and a single-node Apache Kafka 4.2 broker in KRaft mode with 16 topics (8 event streams plus 8 dead-letter topics).
- **Observability:** Prometheus for metrics, Tempo for traces, Grafana for dashboards, all fed by OpenTelemetry and Micrometer.

**The seven services.**

| # | Service | Port | Database | Owner | Purpose |
|---|---|---|---|---|---|
| 1 | Vehicle | 8081 | `vehicle_db` | Person 2 | Vehicle reference data (battery, max charge power, connector, priority class) |
| 2 | Station | 8082 | `station_db` + Redis | Person 2 | Stations, chargers, availability, exclusive charger claims, liveness (heartbeats) |
| 3 | Grid Capacity | 8083 | `grid_db` | Person 1 | The only authority over feeder capacity and reservations |
| 4 | Allocation | 8084 | `allocation_db` | Person 1 | The power-allocation algorithm and the claim-then-reserve orchestration |
| 5 | Charging Session | 8085 | `session_db` | Person 1 | The authoritative lifecycle (state machine) of every charging session |
| 6 | Metering | 8086 | `metering_db` + Redis | Person 2 | Telemetry ingestion and energy accounting |
| 7 | Incident and Recovery | 8087 | `incident_db` | Person 2 | Incidents, reconciliation, dead-letter replay |

**The core idea in one paragraph.** A client asks for charging (`POST /sessions`). The Charging Session service durably records the request and emits `charging.requested`. Allocation picks a charger, claims it at Station, computes how much power to ask for, and asks Grid Capacity to reserve it. Only Grid can commit capacity, and it does so inside one PostgreSQL transaction serialised per feeder. Allocation announces the result (`allocation.created`), Session confirms the reservation with Grid and moves to CHARGING, the simulator streams telemetry through Kafka to Metering, and Metering's progress events let Session mark the charge COMPLETED, after which Grid and Station release what they held.

**Why microservices, honestly.** For a product this size a modular monolith would be simpler and cheaper. The split is used because the course requires it and because the parts really differ in profile: Grid Capacity is correctness-critical and low-volume, Allocation is CPU-bound and replaceable, Metering is high-volume and allowed to fall behind, Incident and Recovery must survive when the others are down. The price is network hops, no cross-service ACID transactions (replaced by reservations, idempotency and reconciliation), the need for distributed tracing, and eventual consistency that has to be explained to users of the dashboard.

---

## 3. Technology stack and versions

Every version below is pinned on purpose and was verified to run together; the project rule is to follow the baseline in ADR-0002 and never invent or bump versions casually.

| Layer | Technology (version) | Why this choice |
|---|---|---|
| Language | Java 21 (compiled with `--release 21`; JDK 25 is installed locally) | The course target; long-term support |
| Framework | Spring Boot 4.0.9, Spring Cloud 2025.1.4 | A known-compatible release train; Boot 4 is new, so most online material still describes 3.x |
| Build | Maven via the Maven Wrapper (`./mvnw`), one root aggregator with 11 modules | No global Maven install needed; one command builds everything |
| Persistence | PostgreSQL 17.11; Flyway migrations; JPA in Person 1's services, plain JDBC in Person 2's | Strong transactions are the point: capacity is guarded by a row lock and a CHECK constraint |
| Cache and counters | Redis 8.6.8, ephemeral (no persistence) | Rate limiting and rebuildable state only; never the source of truth |
| Messaging | Apache Kafka 4.2.2, KRaft mode (no ZooKeeper), single node | Durable, ordered per key, replayable event backbone |
| Gateway | Spring Cloud Gateway (WebFlux), Resilience4j circuit breakers, Redis rate limiter, Spring Security with OAuth2 resource server (JWT) | One entry point for authentication, routing and protection |
| Discovery | Netflix Eureka (Spring Cloud) | Gateways and services find each other by name |
| Resilience | Resilience4j (gateway), bounded retries and TTLs in services | Failures stay local and visible |
| Observability | Micrometer + Prometheus v3.15.1, OpenTelemetry to Tempo 2.10.10, Grafana 13.0.13 | Metrics, traces and dashboards from one standard |
| Frontend | React 18.3.1, TypeScript 5.6.3, Vite 5.4.11, react-router-dom 7.18.7, Vitest 2.1.8 | A control center with typed API calls and fast tests |
| Simulator | Python 3.13 (3.11+ supported), httpx, confluent-kafka | Plays vehicles and charger hardware, produces telemetry |
| Packaging | Docker (multi-stage images, one per service), Docker Compose | Reproducible runs on one laptop |
| Orchestration | Minikube 1.39.0, Kubernetes v1.37.0, kustomize | The evaluation deployment |
| CI | GitHub Actions (workflow exists; never observed running) | Build, test, validate contracts and manifests |

**Two internal libraries.** `libs/gridpulse-platform` is infrastructure only (the transactional outbox, the Kafka relay, idempotent-consumer plumbing, correlation and trace propagation); it deliberately contains no shared domain model, so services cannot couple through a common class. `libs/gridpulse-test-support` holds Testcontainers helpers.

**Two persistence styles, on purpose.** Person 1's services use JPA (and still use the Jackson 2 API under Boot 4); Person 2's use JDBC. This was an explicit decision (ADR-0016 and ADR-0019): rewriting working services to match a style would have added risk without adding value.

**What is deliberately absent.** No service mesh, no OpenTelemetry Collector (traces go straight to Tempo, ADR-0015), no Debezium (the outbox is a polling publisher, ADR-0007), no schema registry (events are JSON validated against JSON Schemas, ADR-0013), and no real hardware protocol such as OCPP.

---

## 4. A charging session from start to finish

A session is born as REQUESTED, is promised power by Grid Capacity, starts charging only after that promise is confirmed, and ends COMPLETED, FAILED or CANCELLED, releasing everything it held. The Charging Session service owns that lifecycle; nobody else writes a session's status.

**The happy path, step by step.**

1. **Request.** A client calls `POST /api/v1/sessions` through the gateway with a vehicle, optional station, initial and target state of charge, and a departure time. The Session service writes the session row and a `charging.requested` outbox row in one local transaction, so an accepted request can never be lost (INV-7). The reply is 202 and the status is REQUESTED.
2. **Allocation starts.** The outbox relay publishes `charging.requested` to Kafka. Allocation consumes it, loads the vehicle and station data from its read models, and chooses a charger.
3. **Claim.** Allocation calls Station synchronously to claim that charger exclusively (a claim is held for 60 seconds unless confirmed). If another session already holds it, Station answers 409 and Allocation tries the next charger.
4. **Reserve.** Allocation computes a power proposal (algorithm `deadline-weighted-1`: it weighs how much energy is needed against how long the car will stay) and calls Grid Capacity synchronously. Grid locks the feeder row, checks `available = capacity - reserved`, grants `min(requested, available)` if that is at least the minimum, and returns a HELD reservation that expires in 30 seconds. If Grid is unreachable, Allocation rejects and retries later; it never assumes capacity (INV-9).
5. **Announce.** Allocation commits its decision and an outbox row, then publishes `allocation.created` with the charger, feeder, reservation and granted kW. If nothing fits it publishes `allocation.rejected` and the session waits.
6. **Confirm.** Session consumes `allocation.created`, moves REQUESTED to RESERVED, and calls Grid to confirm the reservation. A confirmed reservation has no expiry. Only now does the session become CHARGING (INV-4) and publish `charging.started`.
7. **Telemetry.** The simulator plays the charger: it sends heartbeats to Station and readings (power, energy, state of charge) to the Kafka telemetry topic. Metering consumes `charging.started` to create the session's meter state, then ingests readings, deduplicating on `(sessionId, sequence)`.
8. **Progress.** Metering publishes `meter.progress.updated` events. Session consumes them and, when delivered energy reaches the request or the target state of charge is met, moves CHARGING to COMPLETED and publishes `charging.completed`.
9. **Release.** Grid releases the reservation (`SESSION_ENDED`), Station releases the claim, Allocation drops its queue entry, Metering finalises. The charger is available again and the feeder's committed power drops.

**The state machine.**

```
REQUESTED --allocation.created--> RESERVED --confirm OK--> CHARGING --target reached--> COMPLETED
   |  \                              |  \                     |   \
   |   `--rejected (retryable)--> WAITING <--confirm failed---'    `--> PAUSED --resume--> CHARGING
   |        |       ^                 ^   <--revoked capacity----------'      |
   |        |       `--allocation.created                                    `--pause grace over--> WAITING
   |        `--rejected final / departure passed--> FAILED
   `--cancel (from any non-terminal state)--> CANCELLED
COMPLETED, FAILED and CANCELLED are final.
```

**What can interrupt it, and what happens.**

| Event | Effect on the session |
|---|---|
| Allocation finds no charger or no capacity | REQUESTED or WAITING, with a reason such as `NO_CHARGER_AVAILABLE`; a retry queue re-evaluates waiting requests every 10 seconds |
| Reservation expires or confirm fails | RESERVED goes back to WAITING with `attempt + 1` and a fresh `charging.requested` |
| Station goes offline or a charger faults | CHARGING goes to PAUSED, reservation kept for a pause grace of 120 seconds; back to CHARGING on recovery, otherwise WAITING and re-requested |
| Grid capacity is reduced below what is reserved | Reservations are curtailed (see section 9); a revoked one sends the session CHARGING to WAITING for a new allocation |
| Departure time passes while still waiting | WAITING goes to FAILED |
| Operator or vehicle cancels | Any non-terminal state goes to CANCELLED |

**Rules that never bend.** Statuses change only along the allowed transitions; COMPLETED, FAILED and CANCELLED are final; an event for an old attempt or an old reservation is acknowledged and ignored, so duplicates and reordering cannot corrupt a session. Every event of one workflow carries the session id as its correlation id.

**What this looked like live.** In the post-merge demonstration on Minikube, two sessions went REQUESTED, RESERVED, CHARGING within seconds, each granted about 6.7 kW, while the feeder audit showed committed power equal to the sum of the two reservations. When an administrator lowered the feeder to 10 kW, one reservation was curtailed and the other released, committed power fell to 5.6 kW (still under the limit), and the displaced session received a new reservation once capacity returned.

---

## 5. Service-by-service deep dive

Each service has one purpose, owns its tables, publishes events on one topic, and is written so that its failure harms as little as possible. Every service has standard health probes (liveness and readiness), Prometheus metrics, Flyway migrations, and a transactional outbox.

### 5.1 Vehicle service (8081)

**Purpose.** Reference data for electric vehicles: battery capacity, maximum charge power, connector type (CCS2, TYPE2, CHADEMO), priority class (STANDARD, PRIORITY, EMERGENCY). It is the thinnest service and was built first as the template for conventions every other service copies.

- **Owns:** `vehicles` (unique registration number), `outbox_events`, `idempotency_keys`.
- **REST:** `POST/GET /vehicles`, `GET/PUT /vehicles/{id}`. Creation is idempotent with an `Idempotency-Key`; updates use optimistic locking and a `version`.
- **Events:** publishes `vehicle.registered` and `vehicle.updated` on `gridpulse.vehicle.events.v1`; consumes nothing.
- **Failure behaviour:** if Vehicle is down, Allocation keeps working from its own read model of vehicles; if Kafka is down, writes still succeed and the outbox grows until the broker returns.

### 5.2 Station service (8082)

**Purpose.** The registry and health of charging stations and chargers, plus **exclusive charger claims** so two sessions never share one physical charger (invariant INV-3).

- **Owns:** `stations`, `chargers`, `charger_claims` (two partial unique indexes, one per charger and one per session), outbox and processed-events tables. Redis holds a sorted set of heartbeats.
- **REST:** register and read stations; `POST /stations/{id}/heartbeat`, `/offline`, `/online`; `POST /chargers/{id}/fault` and `/recover`; claims via `POST /chargers/{id}/claims`, `DELETE /chargers/{id}/claims/{sessionId}`, `GET /claims`.
- **Claim lifecycle.** A claim is HELD with a 60-second TTL, becomes CONFIRMED when `charging.started` is consumed, and is RELEASED by any terminal session event or by TTL expiry. Two claims racing for one charger are decided by the unique index: one wins, the other gets 409 `CHARGER_UNAVAILABLE`.
- **Liveness.** A station must send heartbeats; a detector runs every 2 seconds and marks stations OFFLINE after the heartbeat timeout (default 15 seconds), publishing `station.offline`. A station returns ONLINE on its next heartbeat. After a restart the detector waits one full timeout before judging (the grace window starts at readiness, not at bean creation; this was a real defect fixed during the project, see ADR-0017).
- **Events:** publishes `station.registered|offline|online`, `charger.faulted|recovered`; consumes `charging.started` (confirm claim), `charging.completed|failed|cancelled` (release claim), and incident events of type TELEMETRY_SILENT.
- **Redis is a soft dependency:** if it is flushed, the detector pauses and no false offlines are produced.

### 5.3 Grid Capacity service (8083)

**Purpose.** The **single source of truth for how much power is committed on each feeder**. It is the only writer of `feeders` and `reservations`, and it calls no other service.

- **Owns:** `feeders` (with a CHECK that reserved power never exceeds capacity), `reservations` (unique request id; partial unique index of one active reservation per session), `capacity_changes`, outbox, processed events, idempotency keys.
- **REST:** `POST/GET /feeders`, `PUT /feeders/{id}/capacity` (reason one of CONFIGURED, TRANSFORMER_DERATE, RESTORED, SIMULATED_FAULT), `GET /feeders/{id}/audit`, `POST/GET /reservations`, `POST /reservations/{id}/confirm`, `DELETE /reservations/{id}`.
- **Reservation behaviour.** Create takes a row lock on the feeder, grants `min(requested, available)` if that reaches the minimum, and returns a HELD reservation expiring in 30 seconds. Confirm turns it into CONFIRMED with no expiry. A sweeper releases expired HELD reservations every 5 seconds, and confirm re-checks expiry itself so a late sweeper can never confirm a stale reservation.
- **Curtailment.** When capacity is lowered below what is reserved, the same transaction reduces reservations toward their minimum (lowest priority, newest first) and, if still above, revokes them, so the invariant holds even at the instant of the change. It publishes `grid.capacity.changed`, `grid.reservation.adjusted` and `grid.reservation.released`.
- **Audit.** The stored counter is recomputed from reservation rows on startup and every five minutes; a mismatch fails readiness and raises a critical incident, with no automatic fix, because it would be a defect.
- **Consumes** `charging.completed|failed|cancelled` and releases the reservation with reason SESSION_ENDED.

### 5.4 Allocation service (8084)

**Purpose.** Turns a charging request into a power proposal and drives the claim-then-reserve protocol. It *proposes*; Grid *commits*.

- **Owns:** `allocation_requests`, `allocation_decisions`, `allocation_policy`, read models `vehicle_profiles` and `charger_profiles`, outbox, processed events.
- **The algorithm** (`deadline-weighted-1`) is a pure function with no I/O: energy needed = (target minus initial state of charge) as a share of battery; required power = energy divided by hours until departure; reject `DEADLINE_INFEASIBLE` if that exceeds what the vehicle or best charger can deliver; requested power = the smaller of vehicle maximum, charger maximum and 1.2 times the required power (a 20 percent margin, but at least the policy's minimum charge power). Priority sent to Grid = class base (30, 60 or 90) plus up to 10 for urgency. The charger chosen is the smallest one that still fits the request, then the one with most feeder headroom; up to three candidates are tried on claim conflicts.
- **Waiting queue.** Rejected-but-retryable requests wait; a scheduler re-evaluates a batch every 10 seconds, and capacity increases or releases also trigger re-evaluation.
- **REST:** `GET /allocations`, `GET /allocations/{id}`, `GET /allocations/queue`, `GET/PUT /policy`.
- **Dependencies:** synchronous calls to Grid (reserve) and Station (claim), each guarded by timeouts and breakers. If Grid or Station is down, the answer is a retryable rejection and the claim is released: when in doubt, do not allocate.

### 5.5 Charging Session service (8085)

**Purpose.** Authoritative owner of the session lifecycle and the state machine described in section 4.

- **Owns:** `charging_sessions` (partial unique index: one open session per vehicle), `session_transitions` (an audit trail of every status change), outbox, processed events, idempotency keys.
- **REST:** `POST/GET /sessions`, `GET /sessions/{id}`, `GET /sessions/{id}/transitions`, `POST /sessions/{id}/cancel|pause|resume`. `POST /sessions` returns 202 and is idempotent.
- **Schedulers.** Re-drives sessions stuck in RESERVED (the confirm call is idempotent), enforces the pause grace and pause timeout, and fails sessions whose departure time has passed.
- **Consumes** allocation, grid, station and metering events; **calls** Grid only for confirm.
- **Safety.** Optimistic locking with up to three retries, and a guard on every event comparing status, attempt and reservation id, so stale or duplicate events are acknowledged and ignored.

### 5.6 Metering service (8086)

**Purpose.** High-volume telemetry ingestion and energy accounting. It must be allowed to fall behind without affecting charging decisions, and catch up afterwards.

- **Owns:** `meter_readings` (daily range partitions, unique on session, sequence and time, created on demand), `session_meter_state` (latest values, cumulative energy, gap counts), outbox, processed events. Redis holds the measured feeder load.
- **Ingestion.** A batch Kafka listener (up to 500 records) does a bulk insert with `ON CONFLICT DO NOTHING`, so duplicates cannot add energy; cumulative energy uses a maximum, never a sum. A reading that arrives before the session context is stored and its progress event is parked until `charging.started` has been consumed.
- **Progress events.** At most one `meter.progress.updated` per session every two seconds (plus the first reading and the target), so downstream load does not follow telemetry volume.
- **REST:** `GET /metering/readings`, `GET /metering/sessions/{id}/summary`, `GET /metering/feeders/{id}/load`.
- **Failure behaviour.** If killed, lag grows (24-hour retention), sessions pause progressing, Incident and Recovery raises TELEMETRY_SILENT, and on restart the backlog drains with no duplicate energy.

### 5.7 Incident and Recovery service (8087)

**Purpose.** Observe, record and converge the system after failures. It runs even when others are down, so it lives in its own service.

- **Owns:** `incidents` (unique open incident per type and subject), `reconciliation_runs` and `_findings`, `dlq_replays`, `session_liveness`, outbox, processed events.
- **Incident rules.** Station offline opens STATION_OUTAGE (high) and station online resolves it; a charger fault opens CHARGER_FAULT; a capacity reduction opens CAPACITY_REDUCTION; silence on a charging session opens TELEMETRY_SILENT; dead-letter growth opens CONSUMER_DLQ; reservation or claim orphans open RESERVATION_ORPHAN. Recovery time is recorded as `gridpulse_incident_recovery_seconds`.
- **Reconciliation** runs every 60 seconds and on demand; it repairs only through the owners' public APIs (see section 9).
- **REST:** incidents (list, get, resolve), reconciliation runs, dead-letter listing and replay (`POST /dlq/{topic}/replay`), replay status. The operational ones are ADMIN-only behind the gateway.

---

## 6. Gateway and Eureka

The gateway is the only door into the system: it authenticates, rate-limits, finds the right service by name through Eureka, shields each service with a circuit breaker, and turns every failure into a controlled error body.

**Routing.** A route table maps path prefixes to services (all resolved through Eureka as `lb://service-name`, overridable with a direct URL for tests):

| Path prefix | Goes to |
|---|---|
| `/api/v1/vehicles` | Vehicle |
| `/api/v1/stations`, `/chargers`, `/claims` | Station |
| `/api/v1/feeders`, `/reservations` | Grid Capacity |
| `/api/v1/allocations`, `/policy` | Allocation |
| `/api/v1/sessions` | Charging Session |
| `/api/v1/metering` | Metering |
| `/api/v1/incidents`, `/reconciliation`, `/dlq`, `/replays` | Incident and Recovery |

Anything not routed is a 404 problem response; actuator endpoints of the services are never reachable through the gateway. The gateway's own health and Prometheus endpoints live on a separate management port (8090) that is not part of the public service.

**What every request goes through, in order.**

1. **Identity-header stripping and correlation id.** Client-supplied `X-User*`, `X-Auth*`, `X-Roles` and `X-Admin-Token` headers are removed. A client-supplied `X-Correlation-Id` is kept if it is a UUID, otherwise a new one is generated; it is echoed on every response, including 401 and 403.
2. **Authentication and authorization** (Spring Security, section 11).
3. **Rate limiting.** A Redis token bucket per client address (refill 200 a second, burst 400). If Redis is down the limiter fails open; it never blocks traffic.
4. **Authorization header removal.** The bearer token is removed before proxying, so the business services never see credentials.
5. **Circuit breaker.** One breaker per downstream service (Resilience4j): it opens when at least 50 percent of the last 20 calls fail (after 10 calls), stays open for 10 seconds, then allows 3 trial calls. The connect timeout is 2 seconds and the response timeout 20 seconds. A fallback controller answers when a breaker is open.
6. **Proxy, with trace context.** The W3C `traceparent` header is preserved so one trace follows the request across services.

**Controlled errors.** All gateway failures are RFC 9457 `problem+json` with a stable `code`: 401 `UNAUTHENTICATED`, 403 `FORBIDDEN`, 404 `NOT_FOUND`, 429 `RATE_LIMITED`, 503 `SERVICE_UNAVAILABLE` (the service is unreachable: refused connection, no route to a deleted Pod, connection reset), 504 `GATEWAY_TIMEOUT`. An unreachable backend was originally returned as 502 in some cases; the deployment on Kubernetes exposed that and it is now consistently 503 and logged with the exception class.

**Eureka.** The discovery server (port 8761) is a single node with self-preservation off, which is a development setting. Services register with their IP address (`prefer-ip-address`), renew every 5 seconds and are evicted after 15 seconds without renewal; the gateway refreshes its registry every 5 seconds and caches load-balancer results for 5 seconds. Consequence seen in the resilience demo: after a Pod is deleted, the gateway can briefly route to the dead instance until its lease expires, which shows up as short-lived 502 or 503 answers for that service while the others stay healthy.

---

## 7. Communication: REST, Kafka, outbox, idempotency, dead letters

**The decision rule.** Use synchronous REST only when the caller must know the outcome before it can safely proceed and a wrong guess is unsafe (capacity, exclusivity). Use Kafka events for facts other services react to, where the reaction may lag, be retried and be replayed. Kafka is never used for request and response.

### 7.1 The synchronous calls

| # | Caller to callee | Call | Why it is synchronous | Timeout and retry | On failure |
|---|---|---|---|---|---|
| S1 | Client to Session (through the gateway) | `POST /sessions` with `Idempotency-Key` | The client needs a durable accept and an id | gateway 3 s; client retries the same key | Nothing stored, or stored and the replay returns it |
| S2 | Allocation to Grid | `POST /reservations` with `requestId` | The capacity decision must be authoritative before it is announced | 800 ms, 1 retry, breaker | Reject `GRID_UNAVAILABLE` (retryable); never assume capacity; release the claim |
| S3 | Allocation to Station | `POST /chargers/{id}/claims` | Exclusivity of a physical charger | 500 ms, 1 retry, breaker | Try the next candidate (max 3), else reject `STATION_UNAVAILABLE` |
| S4 | Session to Grid | `POST /reservations/{id}/confirm` | A session must not charge without confirmed capacity | 800 ms, 2 retries, breaker | Session stays RESERVED; scheduler retries until the reservation TTL, then WAITING |
| S5 | Allocation to Grid or Station | `DELETE` of a reservation or claim | Best-effort compensation after a partial failure | 500 ms, 2 retries | Left to TTL expiry (30 s reservation, 60 s claim) and reconciliation |
| S6 | Incident to Grid, Session, Station | List reads and repair calls | Reconciliation must use the owners' APIs | 2 s, 1 retry | Finding recorded as FAILED, retried next run |

Retries are bounded exponential backoff with jitter and only for idempotent calls. Circuit breakers use a 20-call window, 50 percent failure threshold, 10 seconds open and 3 half-open probes.

### 7.2 The Kafka backbone

Sixteen topics, created by an idempotent script from one authoritative list (`infrastructure/kafka/topics.tsv`). Eight carry events, eight are their dead-letter twins.

| Topic | Partitions | Retention | Key | Producer |
|---|---|---|---|---|
| `gridpulse.vehicle.events.v1` | 3 | 7 days | `vehicleId` | Vehicle |
| `gridpulse.station.events.v1` | 3 | 7 days | `stationId` | Station |
| `gridpulse.grid.events.v1` | 3 | 7 days | `feederId` | Grid Capacity |
| `gridpulse.allocation.events.v1` | 6 | 7 days | `sessionId` | Allocation |
| `gridpulse.session.events.v1` | 6 | 7 days | `sessionId` | Charging Session |
| `gridpulse.telemetry.raw.v1` | 6 | 1 day | `sessionId` | Simulator (as the device) |
| `gridpulse.metering.progress.v1` | 6 | 3 days | `sessionId` | Metering |
| `gridpulse.incident.events.v1` | 3 | 7 days | `incidentId` | Incident and Recovery |
| the same eight with `.dlq` | 1 | 14 days | | the failing consumer |

Keying by `sessionId` means all events of one session are ordered. Automatic topic creation is switched off: topics come only from the list.

**Who reacts to what.**

| Producer and event | Consumers and reaction |
|---|---|
| Session `charging.requested` | Allocation evaluates or queues it |
| Allocation `allocation.created` | Session moves to RESERVED, then confirms with Grid |
| Allocation `allocation.rejected` | Session goes WAITING (retryable) or FAILED |
| Session `charging.started` | Metering (context), Station (confirm claim), Incident |
| Session `charging.completed`, `failed`, `cancelled` | Grid releases the reservation, Station releases the claim, Allocation drops its queue entry, Metering finalises |
| Grid `grid.capacity.changed` | Allocation re-evaluates its queue; Incident records a reduction |
| Grid `grid.reservation.adjusted` | Session updates its allocated kW |
| Grid `grid.reservation.released` | Allocation, and Session when the reason is EXPIRED or REVOKED_CAPACITY |
| Station `station.offline`, `charger.faulted` (and their recoveries) | Allocation read model, Session pauses or resumes, Incident |
| Vehicle `vehicle.registered`, `vehicle.updated` | Allocation read model |
| Simulator `meter.reading.recorded` | Metering |
| Metering `meter.progress.updated` | Session detects completion; Incident detects silence |
| Incident `incident.created`, `incident.resolved` | Station (only TELEMETRY_SILENT) |

### 7.3 The event envelope

Every event is JSON validated against a JSON Schema (23 event schemas, each with an example, checked by `python scripts/validate-contracts.py`). The envelope is:

```
{ "eventId": "<uuid>", "eventType": "charging.started", "schemaVersion": 1,
  "occurredAt": "<UTC timestamp>", "producer": "Charging Session Service",
  "aggregateType": "Session", "aggregateId": "<uuid>",
  "correlationId": "<uuid>", "causationId": null,
  "payload": { ... } }
```

The Kafka record also carries headers: `x-event-id`, `x-event-type`, `x-correlation-id` and the W3C `traceparent`. For charging, allocation and grid events the correlation id is the session id, so one workflow can be followed by one id across services.

### 7.4 Transactional outbox: no lost events

A service must change its state and tell the world, and those two things cannot be one atomic action across a database and Kafka. The solution is the **transactional outbox**: the service inserts an `outbox_events` row in the same database transaction as its state change. A relay later publishes unpublished rows to Kafka and sets `published_at`.

- The relay takes a PostgreSQL advisory lock, reads the oldest unpublished rows in id order, sends with `acks=all` and an idempotent producer, waits for acknowledgement, then marks them published. This keeps order and allows one active publisher per database (ADR-0007 and ADR-0018).
- The guarantee is **at-least-once, ordered per key**. A crash between the Kafka acknowledgement and the `published_at` update republishes the row, so duplicates are expected and consumers must cope.
- If Kafka is down, writes still succeed and the outbox grows; it drains on recovery. The metric `gridpulse_outbox_pending` and the check "no unpublished outbox rows left in any of the seven databases" are part of the verification.
- Trace context is stored with the outbox row and sent as a record header, so the consumer span links back to the originating span even though the relay runs on another thread.

### 7.5 Idempotent consumers: duplicates are harmless

| Where | Key | Behaviour on a duplicate |
|---|---|---|
| `POST /sessions`, `/vehicles`, `/stations`, `/feeders` | `Idempotency-Key` header | Same response is replayed; same key with a different body is 422 `IDEMPOTENCY_KEY_REUSED` |
| `POST /reservations` | `requestId` | Same reservation, never reserved twice |
| `POST /chargers/{id}/claims` | charger and session | Same claim |
| Confirm, release, claim release | resource state | No-op success |
| Every Kafka consumer | consumer name and `eventId` in `processed_events` | Skipped |
| Telemetry | session and sequence | `ON CONFLICT DO NOTHING` |

The project verified this by re-publishing 42 duplicate messages (14 events, three times each) on the live cluster: sessions, the feeder, processed events and incidents were identical afterwards and no new outbox rows appeared.

### 7.6 Dead letters

A consumer retries transient errors in process (three attempts with 200, 400 and 800 ms backoff). A message that still fails, or that can never succeed (cannot be deserialised, violates the schema), is published to `<topic>.dlq` with headers `x-dlq-reason`, `x-dlq-exception` and the original topic, partition and offset, and then the offset is committed. **A poison message must never block a partition.** Incident and Recovery watches the dead-letter topics, raises a CONSUMER_DLQ incident when they grow, and can replay records to the original topic (`POST /dlq/{topic}/replay`, ADMIN only).

---

## 8. Data architecture

**One PostgreSQL server, seven databases, seven roles.** Each service has its own database and its own login role (`gp_vehicle`, `gp_station`, `gp_grid`, `gp_allocation`, `gp_session`, `gp_metering`, `gp_incident`). The database owner is that role, `PUBLIC` is revoked, and a role cannot even connect to another service's database. That is the mechanical form of the rule "no cross-service database access, no shared tables, no cross-database foreign keys". One server hosting seven separate databases is **not** a shared database: nothing is shared except the machine. (In a real deployment each could move to its own server without code changes.)

Verified on the cluster: every role opened only its own database (7 allowed, 42 cross-access attempts refused with `permission denied for database`), and no business table existed in more than one database.

**Who owns what.**

| Database | Key tables | Notable constraints |
|---|---|---|
| `vehicle_db` | `vehicles` | Unique registration number |
| `station_db` | `stations`, `chargers`, `charger_claims` | Two partial unique indexes: one active claim per charger, one per session |
| `grid_db` | `feeders`, `reservations`, `capacity_changes` | `CHECK (reserved_kw <= capacity_kw)`; unique `request_id`; one active reservation per session |
| `allocation_db` | `allocation_requests`, `allocation_decisions`, `allocation_policy`, read models `vehicle_profiles` and `charger_profiles` | Unique decision per session and attempt |
| `session_db` | `charging_sessions`, `session_transitions` | One open session per vehicle (partial unique index); append-only transition log |
| `metering_db` | `meter_readings` (daily partitions), `session_meter_state` | Unique on session, sequence and time |
| `incident_db` | `incidents`, `reconciliation_runs`, `reconciliation_findings`, `dlq_replays`, `session_liveness` | One open incident per type and subject; one running reconciliation |

Every database also has its own copy of `outbox_events`, `processed_events` and `idempotency_keys` (same shape, never shared), plus `flyway_schema_history`.

**Conventions.** UUID identifiers generated by the application, UTC `timestamptz`, `numeric(10,3)` for kW and kWh, text plus CHECK for enums, a `version` column for optimistic locking on concurrently mutated tables. Allocation's read models are copies fed by events: never authoritative, rebuildable by replaying the vehicle and station topics. Redis is used only for ephemeral, rebuildable state (rate limiting, station heartbeats, measured feeder load) and is never authoritative.

**Migrations.** Flyway runs inside each service at startup against its own database; on the cluster every database reported its migrations applied with none failed (incident_db has two, the others one).

---

## 9. Consistency: invariants, the reservation protocol, reconciliation

This is the heart of the project. The architecture document that defines it says: if code and that document disagree, the code is wrong.

### 9.1 The nine invariants

| ID | Invariant | Enforced by |
|---|---|---|
| INV-1 | For every feeder, the sum of granted power of HELD and CONFIRMED reservations never exceeds capacity at any committed database state | Grid: per-feeder row lock, a counter, and a CHECK constraint |
| INV-2 | A session has at most one active reservation | Grid: partial unique index |
| INV-3 | A charger has at most one active claim, and a session at most one | Station: partial unique indexes |
| INV-4 | A session is CHARGING only with a confirmed reservation | Session: CHARGING is reachable only through a successful confirm |
| INV-5 | Session status changes only along allowed transitions; terminal states are final | Session: transition table plus optimistic lock |
| INV-6 | A vehicle has at most one open session | Session: partial unique index |
| INV-7 | An accepted request is never lost | Session: row and outbox row in one transaction |
| INV-8 | Processing the same event twice has the same effect as once | `processed_events` plus state guards |
| INV-9 | When in doubt, do not allocate | Allocation and Session control flow |

### 9.2 Why capacity cannot be over-committed

Only Grid Capacity writes capacity. Allocation merely *proposes*; capacity exists only once Grid has returned a reservation. Every Grid mutation is one transaction:

```
BEGIN;
  SELECT capacity_kw, reserved_kw FROM feeders WHERE feeder_id = :f FOR UPDATE;   -- one writer per feeder at a time
  -- if a reservation with this request_id exists, return it unchanged
  available := capacity_kw - reserved_kw
  granted   := min(requestedKw, available)
  if granted < minKw: ROLLBACK; return 409 INSUFFICIENT_CAPACITY
  INSERT reservation (HELD, granted_kw, expires_at = now() + 30 s)
  UPDATE feeders SET reserved_kw = reserved_kw + granted, version = version + 1
  INSERT outbox row
COMMIT;
```

Because all writers of one feeder run one at a time, `available` is exact when read. The CHECK constraint is defence in depth: a bug that tries to over-commit fails the statement instead of corrupting state. Optimistic locking was rejected for this hot path because under contention it wastes work in retries and makes the invariant depend on retry code (ADR-0004). The price: one feeder is a serialisation point.

The counter `reserved_kw` is derived from reservation rows; the audit endpoint recomputes the sum and compares, and a mismatch is treated as a critical defect.

**Reservation lifecycle.** HELD (30 seconds) becomes CONFIRMED on confirm, or RELEASED on expiry, on a confirm after expiry, or on abort. CONFIRMED has no timer and ends RELEASED when the session ends, when capacity is curtailed, or by reconciliation. Duplicate creates by the same `requestId` return the same reservation.

### 9.3 Capacity reduction: curtailment inside the transaction

`PUT /feeders/{id}/capacity` runs under the feeder lock. If the new capacity is at least what is reserved, it just changes. Otherwise the same transaction curtails:

1. Order active reservations by priority ascending, then newest first.
2. **Pass 1:** reduce each toward its minimum power until the total fits.
3. **Pass 2:** if it still does not fit, release reservations (reason `REVOKED_CAPACITY`) in the same order.
4. Update the feeder in one statement so the CHECK sees the final row, record the change, and write outbox rows (`grid.capacity.changed`, `grid.reservation.adjusted` per reduced reservation, `grid.reservation.released` per revoked one).

So INV-1 holds at every committed state, including the instant of the reduction. The *physical* draw may lag the books for a few seconds until Session applies the new power; the project measures that gap instead of claiming it is zero. When capacity later increases, Allocation re-evaluates waiting requests.

### 9.4 What happens when something crashes mid-protocol

| Failure point | What is left behind | Recovery |
|---|---|---|
| Allocation dies after the claim, before the reserve | A HELD claim | The event is redelivered (offset not committed); the same ids make the claim call idempotent; otherwise the claim expires in 60 s |
| Allocation dies after the reserve, before saving | A HELD reservation | Redelivery reuses the same `requestId`, so Grid returns the same reservation; otherwise it expires in 30 s |
| Allocation dies after commit, before the event leaves | An outbox row | The relay publishes after restart |
| Grid times out but actually committed | A HELD reservation unknown to Allocation | A retry with the same `requestId` returns it; otherwise it expires (capacity held for at most the TTL: the safe direction) |
| Grid unreachable | Nothing | Reject as retryable, release the claim (INV-9) |
| Session dies after confirm, before commit | CONFIRMED reservation, session RESERVED | A scheduler re-drives RESERVED sessions; confirm is idempotent |
| Confirm arrives after the TTL | Reservation already released | 409; session goes WAITING and is re-requested |
| Grid is down for a while | Existing CONFIRMED reservations stay | Charging continues at the granted power; new requests queue |

### 9.5 Reconciliation: the safety net

Incident and Recovery runs checks every 60 seconds and on demand, reading through public list endpoints and repairing only through the owners' public APIs. A repair is attempted only if the inconsistency is seen in two consecutive runs, so in-flight events are given a chance to land.

| Check | Detects | Repair |
|---|---|---|
| R1 | An active reservation whose session is terminal or unknown | Delete the reservation (reason MANUAL_RECONCILIATION) |
| R2 | A session RESERVED, CHARGING or PAUSED whose reservation is released or missing | Cancel the session (reason RECONCILIATION); the client re-requests |
| R3 | An active claim whose session is terminal or unknown | Release the claim |
| R4 | A feeder audit mismatch | None automatic: a critical incident, because it would be a defect |
| R5 | A non-terminal session with no state change for too long | Cancel it and open SESSION_STUCK |

### 9.6 What is deliberately not guaranteed

Exactly-once processing end to end (the system provides at-least-once plus idempotency); cross-service snapshots (a dashboard may briefly show a reservation before its session); and zero loss of telemetry (readings are a best-effort stream, while accepted commands and requests are not lost).

### 9.7 Evidence that the invariants hold

A suite of database-level checks reads the authoritative databases directly: INV-1 (committed power at most capacity and the counter equals the sum of active grants on every feeder), INV-2, INV-3, INV-4, INV-5 (every recorded transition is allowed), INV-6, INV-7 (every session has its `charging.requested` outbox row; outboxes drain), INV-9 (every created allocation references a reservation Grid really granted), terminal sessions release their reservation and claim, no duplicate unresolved incidents, no session stuck before CHARGING. It was run after every chaos kill and after the Kubernetes outage demonstration, and passed each time (see sections 10 and 15).

---

## 10. Resilience and recovery

**The guiding rule is fail safe, not fail open.** For anything touching capacity an error means "no": availability of *new* allocations is sacrificed before the correctness of committed ones.

### 10.1 The mechanisms

| Mechanism | Where | Default |
|---|---|---|
| Timeouts | Every HTTP client, database and Redis call | HTTP connect 300 ms; JDBC socket 5 s; connection acquisition 1 s; no unbounded waits |
| Retry | Idempotent HTTP calls only | Up to 2 retries, backoff 100 ms doubling with jitter; never on 4xx |
| Circuit breaker | Allocation to Grid and Station, Session to Grid, Incident to all, and the gateway per route | 20-call window, 50 percent failures, 10 s open, 3 probes |
| Bulkhead | Allocation's outbound clients (separate pools for Grid and Station) as designed; the design also lists a per-route bulkhead at the gateway, but only its circuit breakers were verified here | 20 concurrent per dependency, so a slow Station cannot starve Grid calls |
| Consumer retry and dead letter | All Kafka consumers | 3 attempts (200, 400, 800 ms), then the `.dlq` topic and the offset moves on |
| Outbox | All publishers | The relay runs about every 200 ms and survives a broker outage |
| Graceful shutdown | All services | 30 s drain; consumers stop before connection pools close |
| Health | All services | Liveness = process up; readiness = database + Kafka (+ Grid: audit consistent). A failing readiness removes the instance from traffic instead of restarting it |
| TTLs | Reservations (30 s) and claims (60 s) | A crashed allocation can leak capacity or a charger for a bounded time only |

### 10.2 What still works when something is down

| Down | Still works | Degraded or blocked | Safe behaviour |
|---|---|---|---|
| Grid Capacity | Existing charging continues at the granted power; reads; telemetry | No new allocations (queued), no confirm | No capacity is granted without Grid |
| Allocation | Existing sessions; creating sessions (202, queued) | Sessions stay REQUESTED until it returns | `charging.requested` is kept in Kafka for 7 days |
| Station | Existing sessions and reservations | Claims fail, no heartbeat detection | The read model keeps the last known state |
| Metering | Charging continues | Progress stops, sessions cannot complete; TELEMETRY_SILENT is raised | Telemetry piles up in Kafka and Metering catches up |
| Session | Reservations expire after their TTL | No new sessions, no transitions | Capacity leak bounded by the TTL |
| Vehicle | Everything except registration | New vehicles unknown to Allocation (retryable) | The read model serves known vehicles |
| Incident and Recovery | The whole charging path | No reconciliation, no replay | It catches up on return |
| Kafka | Synchronous reads, session creation (outbox grows), REST reservations | All event flows stall | Nothing lost; flows resume |
| One PostgreSQL database | Every other service | That service fails readiness | No partial writes |
| Redis | Everything business-critical | No liveness detection; stale load figure | No false "station offline" |

### 10.3 Startup recovery

Each service reconciles itself on start: Grid runs Flyway and the capacity audit and stays not-ready on a mismatch; Allocation reloads waiting requests and re-attempts any request without a decision using the same ids; Session re-drives RESERVED sessions and checks pause and departure deadlines; Station gives stations a full heartbeat timeout of grace so a restart causes no false offline events; Metering resumes from committed offsets and rebuilds the Redis load figure; Incident rebuilds its detector state and does not auto-resolve incidents until fresh data arrives.

### 10.4 Chaos scenarios and what they proved

The chaos harness (`tests/chaos/`) injects a fault, keeps traffic flowing, then verifies the invariants from the databases.

| Scenario | Fault | Result |
|---|---|---|
| grid-kill | Kill Grid Capacity during traffic | PASS 16/16 after two failing runs exposed defects |
| allocation-kill | Kill Allocation | PASS 16/16 |
| session-kill | Kill Charging Session | PASS 16/16 |
| burst-restart | Restart under a burst | PASS 16/16 |
| incident-kill, kafka-pause, out-of-order, consumer-resume | Respective faults | PASS |
| station-kill | Kill Station; heartbeats stop and resume | PASS 7/7 (three valid runs, default timers) |
| metering-kill | Kill Metering; backlog drains | PASS 15/15, 15/15, 13/13 |
| duplicate-delivery | Re-deliver events | PASS 7/7, three times |

The first four and the broker-level scenarios ran against host processes; station-kill, metering-kill and duplicate-delivery ran on the isolated container stack. All of these ran **before gateway authentication existed** and were not repeated on Kubernetes (the Kubernetes demonstration used different faults, below).

**Real defects the chaos work found and fixed.**

- *Grid-kill:* a new allocation round never reached Allocation (the stored request kept the old round), so sessions stayed WAITING forever.
- *Allocation-kill:* the grace period for an unknown vehicle counted the outage time, so requests were rejected for the wrong reason after a restart.
- *Station-kill:* the heartbeat detector's startup grace began when the object was constructed, not when the web server was ready; on a slow start every station flapped OFFLINE. The grace now starts at readiness (with a regression test).

**Failures that were not defects of the system** (and how they were classified): a harness that equated generated readings with stored ones; thresholds calibrated for an old simulation speed; global assertions on sets that legitimately change; a host that went to sleep in the middle of a kill-and-restart (an 18,967 second "outage"); and Windows' `localhost` resolving to IPv6 first and stalling (all tooling now uses 127.0.0.1).

### 10.5 The Kubernetes outage demonstration

On Minikube a script scales **only** the Allocation Deployment to zero and probes the system through the authenticated gateway:

- Vehicles, stations, feeders, sessions and incidents kept answering 200 on every probe (slowest about 0.9 s on the merged build).
- `/allocations` answered a controlled 503 `SERVICE_UNAVAILABLE` problem response.
- A charging request submitted during the outage was accepted (202) and stayed REQUESTED, not lost.
- After scaling back up, Allocation was Ready in about 70 to 100 seconds on this laptop, Eureka showed it UP, and the queued session reached CHARGING by itself about 75 to 110 seconds after the restore.
- The invariant suite then passed: no duplicate active reservation, no double or leaked claim, no session stuck.
- Separately, deleting a single Vehicle Pod showed Kubernetes self-healing (a different mechanism from the deliberate scale-to-zero): the new Pod was Ready in 37 to 107 seconds across runs; the Vehicle API answered controlled 502 or 503 responses until the dead endpoint left Eureka.

The final run scored 30/30; earlier runs (28 to 29 of 30) exposed a real gateway defect (an unreachable backend returned 502 instead of 503) plus three defects of the test harness itself, all fixed. With one replica per service there is nothing else to route to while a service's only Pod restarts; that limitation is documented.

---

## 11. Security

Until the evaluation rubric arrived, the project deliberately had **no authentication** (ADR-0011). The rubric made authentication at the gateway mandatory, so ADR-0020 replaced that decision. Authentication now lives in exactly one place: the API gateway.

**Login and tokens.**

- `POST /api/v1/auth/login` takes a username and password and returns `{accessToken, tokenType, expiresInSec, username, roles}`.
- Two accounts exist: `operator` (role OPERATOR) and `admin` (roles ADMIN and OPERATOR). They are provisioned from environment variables, never from the repository: the plain password is hashed with **BCrypt** (cost 10) in memory at startup, or a ready hash can be supplied. An account with no password is disabled.
- An unknown user and a wrong password get the identical answer (401 `INVALID_CREDENTIALS`), and a dummy hash is compared for unknown users so timing does not reveal which usernames exist.
- The token is an **HS256 JWT** signed with `GRIDPULSE_JWT_SECRET` (at least 32 characters; the gateway refuses to start without it). Claims: issuer `gridpulse-gateway`, audience `gridpulse-api`, subject, roles, issued-at, expiry (default 30 minutes), and a unique id.

**What the gateway checks on every request.** Signature and algorithm, expiry (zero clock skew), issuer and audience. Then authorization by route:

| Who | May call |
|---|---|
| Nobody (public) | `POST /api/v1/auth/login` and CORS preflight |
| Any valid token (OPERATOR or ADMIN) | All other `/api/v1` business routes |
| ADMIN only | The dead-letter, replay and reconciliation endpoints; station offline and online; charger fault and recover; incident resolve; changing a feeder's capacity |

**Answers.** 401 `UNAUTHENTICATED` for a missing, malformed, wrongly signed, expired or wrong-issuer or wrong-audience token (with `WWW-Authenticate: Bearer`); 403 `FORBIDDEN` for a valid token with an insufficient role. Both are RFC 9457 problem responses carrying the correlation id.

**Defence details.**

- The `Authorization` header and client-supplied identity headers (`X-User*`, `X-Auth*`, `X-Roles`, `X-Admin-Token`) are removed before a request is proxied, so a client cannot claim an identity and the services never see credentials. The old `X-Admin-Token` mechanism no longer exists.
- Actuator is never routed. The gateway's own health sits on the management port, which is reachable without a token only on that port; the same path on the public port needs a token and is not routed anyway.
- The frontend's nginx proxy protects its two non-gateway paths (`/prom`, `/sim`) by asking the gateway to verify the token first (`/api/v1/auth/verify` and `/verify-admin`).
- Secrets (database passwords, JWT secret, account passwords) come from `.env`, which is git-ignored. On Kubernetes the Secret `gridpulse-secrets` is created from `.env` by the deployment script and never appears in a manifest. A scan of the whole feature branch for private keys, tokens, JWT-shaped strings and the real `.env` values found nothing committed.

**The trust boundary.** The business services do **not** authenticate. They are safe only because they cannot be reached except through the gateway: on Kubernetes every Service is `ClusterIP`, there is no Ingress, no NodePort and no LoadBalancer, and access for a person is by `kubectl port-forward` to the gateway and the frontend only. NetworkPolicies are present as defence in depth; a connection attempt from another namespace was observed blocked, but enforcement by this cluster's network plugin was not proven with a control run. In the host-process development mode, direct service ports exist and are unauthenticated by design.

**Frontend.** A login page; the token is kept in `sessionStorage` (cleared when the tab closes, never in a URL or log); it is sent as a bearer header; logging out, reaching the expiry time, or receiving a 401 ends the session and shows "Your session has expired". The simulator and every test, chaos and load tool log in by themselves with credentials from the environment.

**Verified.** Gateway tests (12 authentication cases and 5 routing cases) cover: valid login; invalid and unknown credentials; missing, malformed, wrongly signed, expired, wrong-issuer and wrong-audience tokens; header stripping and trace preservation; OPERATOR denied and ADMIN allowed on administrative routes; the verify endpoints; and management-port versus public-port health. On the cluster, 12 live checks passed, including a tampered signature, spoofed identity headers, and "no NodePort, LoadBalancer or Ingress".

**Honest limits.** Two environment-provisioned accounts only; no token revocation before expiry (rotating the secret invalidates everything); no login lockout or rate limit on the login route (BCrypt slows guessing, nothing else); no TLS (port-forward on 127.0.0.1); no real identity provider; Kafka and PostgreSQL traffic inside the cluster is plain and unauthenticated.

---

## 12. Observability

Two audiences, two tools: Grafana for system health and the experiments, the React app for business operations. Neither shows invented numbers.

**The pipeline.** Every Spring service exposes Micrometer metrics at `/actuator/prometheus`; Prometheus scrapes them (every 5 seconds in the design). Every service exports OpenTelemetry traces directly to Tempo over OTLP/HTTP (port 4318), with no Collector in between (ADR-0015). Grafana reads both. Logs are structured JSON carrying trace id, span id and correlation id, written to standard output.

**Tracing.**

- REST calls carry the W3C `traceparent` header automatically, including the service-to-service REST clients (a defect found in this project: they were created without the observation registry and so started separate traces until fixed).
- Kafka: the trace context is stored with the outbox row and sent as a record header; the consumer continues the trace, so one trace id crosses the Kafka hop. Producer "send" spans are not emitted by design (the relay runs on another thread).
- **Verified on Kubernetes:** one trace id supplied at the gateway was found in Tempo across seven services with 18 spans, including six Kafka consumer spans (gateway, Session, Allocation, Grid, Station, Metering, Incident).

**Correlation ids.** The gateway creates `X-Correlation-Id` if absent (or keeps a client UUID); it flows into logs, outgoing HTTP headers, the event envelope and the Kafka header, and is echoed in every error. For a charging workflow it equals the session id, so one id follows the session through every event.

**Metrics.** Custom metrics use the prefix `gridpulse_`. Technical examples: HTTP latency and error rate, Kafka consumer lag, JVM and connection-pool use, circuit-breaker state, outbox backlog and age, dead-letter counts, ignored and duplicate events. Domain examples: active sessions by status, charging requests, session transitions, time to charging, feeder capacity, reserved and available power, capacity violations (should stay zero), reservation operations, heartbeats, claims, meter readings ingested, duplicates, gaps, ingest lag, and incident recovery time.

**Dashboards.** Six Grafana dashboards are provisioned from generated JSON (a generator script plus a CI drift check): system overview, EV and grid, Kafka events, Kafka processing, resilience and chaos, resilience and recovery.

**What was verified, and what was not.**

- On the container stack (Docker Compose), every PromQL expression of every dashboard was executed against live Prometheus: **69 returned data, 0 empty, 0 errors** after a simulation ran and controlled events were produced. The seven panels that were initially empty were classified one by one: one query had a genuine label mismatch (fixed), four were simulator panels missing a scrape job (added), and two only have data after a first recovery or dead letter.
- On Kubernetes, only Tempo (traces) was exercised. Prometheus and Grafana were deployable and started, but they did not fit next to the core stack in the six-gigabyte Minikube node under load, so they were scaled to zero and **the dashboards were not re-validated on Kubernetes**. Grafana screenshots were never captured (headless browser could not start with little free memory).

---

## 13. The React control center and the Python simulator

### 13.1 The control center (frontend)

A React 18 and TypeScript single-page app built with Vite, served by nginx in the container image, and talking only to the gateway. It is the "operator" view: business operations rather than low-level system health (that is Grafana).

**Screens (eight).**

| Screen | What it shows or does |
|---|---|
| Overview | Live tiles: registered vehicles, stations online, active sessions, allocated power |
| Vehicles | List and register vehicles |
| Charging stations | Stations and chargers with their status (AVAILABLE, OCCUPIED, offline) |
| Grid management | Feeders, utilisation, the audit, and changing capacity (with a warning note explaining the curtailment before it is applied) |
| Charging sessions | Session list and detail: the history timeline (REQUESTED, RESERVED, CHARGING), the allocation decisions, progress |
| Incidents | Incident list and resolve |
| Simulation control | Start and stop simulation runs (needs the simulator's control API; see below) |
| System health | Read-only Prometheus instant queries |

**How it is built.** One small API client turns every error response into a typed error carrying the HTTP status, the stable error code, a readable one-liner and the correlation id (never a stack trace); creating things sends a fresh `Idempotency-Key`; a polling hook refreshes tiles about every two seconds. Authentication was added in the rubric sprint: a login page, a session kept in `sessionStorage`, a bearer header on every call, a logout button, and a proactive expiry check; a 401 or an expired token returns the user to the login page with a notice.

**Tests and checks.** 29 unit tests (Vitest and Testing Library) including six for authentication (token sent only when signed in, expired session dropped, 401 ends the session, login form behaviour); lint, type-check and a production build all pass. After the merge the app also ran on react-router 7.18.7 in a real browser for the first time; the earlier browser end-to-end test (11 of 11 checks, against the host-process stack) was not repeated on that version.

**A known gap.** On Kubernetes the "Simulation control" screen does not work, because the simulator's control API runs on the host and is not wired into the cluster; simulations are started from the command line instead. (The frontend's own README still says "not implemented", which is stale.)

### 13.2 The simulator

A standalone Python program, not one of the seven business services. It plays the outside world: vehicles, drivers, charger hardware and grid faults. It never touches a database and never decides allocations: it learns the power granted to a session by polling the session, and charges at the smaller of the grant and the vehicle's limit.

**What it does.** Registers feeders, stations, chargers and vehicles through the gateway; requests charging sessions; sends station heartbeats; emulates the charging physics (state of charge grows with power times time over battery capacity); publishes `meter.reading.recorded` events straight to the Kafka telemetry topic; cancels sessions on a vehicle disconnect; and injects faults.

**Two clocks.** Simulated time can run faster than wall time (`speed=60` means one wall minute is one simulated hour). Simulated time drives behaviour (arrivals, dwell times, state-of-charge growth); API calls and heartbeats are paced in wall time. The departure time sent to the API is converted so deadlines agree with the services' wall clock. High speeds are the lever for a high telemetry volume.

**Determinism.** One seed produces independent random generators per component (arrivals, fleet, faults, per-vehicle behaviour), and the whole action plan is generated up front from the seed, so two runs with the same scenario and seed plan the same actions (the plan has a SHA-256 fingerprint in the summary).

**Scenarios.** Sixteen scenario files, validated against a JSON Schema: normal demand, morning and evening peaks, a sudden arrival spike, a transformer derate, a station outage, charger disconnects, high telemetry volume, recovery after a service failure, plus the "real flow" scenarios used by the integration tests (for example `real-flow-gateway`: one feeder of 50 kW, one station with two chargers of 22 and 11 kW, two vehicles).

**Command line.** `python -m gridpulse_sim validate|plan|run|load`. A run writes `actions.ndjson` (every action with its status and latency), `summary.json` (counts, HTTP statistics, plan fingerprint), `topology.json` (the created ids) and can expose Prometheus metrics on a port. Since authentication, it logs in using credentials from the environment (`GRIDPULSE_ADMIN_PASSWORD`).

**The simulator is not the load generator.** The simulator produces domain-realistic traffic; the HTTP load tests are a separate, open-loop Python driver (`tests/performance/load.py`, because k6 is not installed) that hits endpoints at chosen rates.

---

## 14. Deployment

GridPulse can run three ways. Each is a different trade-off between speed of development and realism.

| Mode | What runs where | Command |
|---|---|---|
| A. Development | Infrastructure in Docker; the services as local processes on ports 8081 to 8087 | `bash scripts/infra-up.sh` then `bash scripts/stack-up.sh --build --fast --gateway` |
| B. Docker Compose | Everything in containers (one project, profiles `infra`, `obs`, `apps`, `edge`) | `bash scripts/compose-up.sh full --build` |
| C. Kubernetes | Everything as Deployments in Minikube, namespace `gridpulse` | `bash scripts/k8s-up.sh --build` |

There is also an **isolated test environment** (`scripts/iso-env.sh`): a separate Compose project named `gridpulse-iso` with its own volumes, deterministic data fixtures, and a guarded reset (it requires an environment flag and a typed confirmation, refuses any project name other than `gridpulse-iso*`, and never touches the development volumes). It is where the chaos and performance experiments ran so that they never risked the development database.

### 14.1 Docker images and Compose

Each service has a small Dockerfile that copies the jar built by the Maven Wrapper into a Temurin 21 JRE image, runs as a non-root user and sizes the heap from the container limit. The Compose file defines PostgreSQL 17 with an init script that creates the seven databases and roles, Redis (no persistence), Kafka in KRaft mode plus a one-shot job that creates the topics, Prometheus, Tempo, Grafana, and every application. Memory limits are set per container; ports of the data stores are published on 127.0.0.1 only.

### 14.2 Kubernetes on Minikube (the evaluation deployment)

**The cluster.** Minikube 1.39.0 with the Docker driver and the containerd runtime, Kubernetes v1.37.0, one node with 6 CPUs and 6 GB of memory inside Docker Desktop's 8 GB VM. Because the node uses containerd (no Docker daemon inside), the script builds images with the host Docker and loads them into the node with `minikube image load`.

**The manifests** (`infrastructure/kubernetes/`, applied with kustomize):

- `base/`: the namespace; PostgreSQL (a Deployment with a 2 GiB persistent volume and an init ConfigMap generated from the Compose init script, so there is one source); Redis (ephemeral); Kafka (a KRaft broker with a 2 GiB persistent volume and a Job that creates the 16 topics from the same list Compose uses); Eureka; the gateway; the seven services; the frontend; and NetworkPolicies. The repetitive application manifests are **generated** by `scripts/dev/gen_k8s.py` and committed; CI checks they match the generator.
- `observability/`: an optional overlay that adds Prometheus, Tempo and Grafana with the same dashboards and data sources as Compose.
- `secrets.example.yaml`: a template only. The real Secret is created from `.env` by the script, so no secret value is ever in a manifest.

**What every application Pod has.** A startup probe (generous: up to 10 minutes, because ten JVMs starting at once on a laptop are slow), a readiness probe, a liveness probe, resource requests and limits (for example 512 to 640 MiB per service), `enableServiceLinks: false`, and no mounted service-account token. An init container waits for PostgreSQL, Kafka, Redis and Eureka before the service starts.

**Services and access.** Every Service is `ClusterIP`. Nothing is exposed outside the cluster. A person reaches the system through `kubectl port-forward` to the gateway (8080) and the frontend (5173 to port 80), and, for host-side tools, to Kafka (9092, a second listener advertised as 127.0.0.1) and Eureka.

**Pitfalls that were found by actually deploying, and fixed.**

| Problem | Cause | Fix |
|---|---|---|
| The Kafka container misbehaved | A Service named `kafka` injects a `KAFKA_PORT=tcp://...` variable that the Kafka image interprets as configuration | `enableServiceLinks: false` on every Pod |
| Kafka could not reach its own advertised name before it was Ready | A normal Service has no endpoints for a not-yet-ready Pod | A headless Service with `publishNotReadyAddresses` |
| Kafka became unresponsive under load | The readiness probe started a full JVM every 10 seconds | A cheap TCP readiness probe |
| The gateway Pod never became Ready | Spring Security also guarded the management port, so its health probe got 401 | Management-port actuator paths are open only on that port |
| The frontend crashed on start | The security context dropped the capabilities nginx needs to start | No dropped capabilities for that one image |
| Services restarted during start-up | Probes too short for a loaded machine | Startup probes allow up to 10 minutes |
| `minikube docker-env` failed | The node has no Docker daemon (containerd) | Build on the host and `minikube image load` |
| An unreachable backend returned 502 | A transport error class was not mapped | Unavailable backends are a 503 and are logged |

**Resource reality.** The thirteen application Pods plus the data stores use about 3.2 to 5 GB of the node's 6 GB. Adding Prometheus, Tempo and Grafana pushed the node to about 5.5 GB and probes timed out across the cluster, so Grafana and Prometheus are scaled to zero while only Tempo (for traces) stays. A cold first start takes 25 to 40 minutes mostly because of image downloads; a warm restart takes a few minutes.

**Scripts.** `k8s-up.sh` (start Minikube, build and load images, create the Secret, apply, wait in order: PostgreSQL, Kafka, topics, Redis, Eureka, then the applications), `k8s-status.sh`, `k8s-smoke.sh`, and `k8s-down.sh` (scale to zero and stop Minikube, keeping the data; `--delete` removes the namespace). The scripts stop, and never remove, any running GridPulse Compose containers so two stacks never compete for memory.

---

## 15. Testing and verification

**The rule of the project:** a result is reported as passed only if the command was run and its output seen. The evidence files live in `docs/progress/evidence/`.

### 15.1 Automated suites

| Suite | What it covers | Result when last run |
|---|---|---|
| Java, all modules (`./mvnw -B verify`, Testcontainers for PostgreSQL, Kafka, Redis) | Unit and integration tests of the platform library and every service | BUILD SUCCESS, all 12 reactor entries, 11 min 50 s: platform 16, Vehicle 10, Station 17, Metering 18, Incident 42, Grid 13, Allocation 25, Session 49, gateway 17 |
| Gateway security tests | Login, invalid credentials, missing, malformed, forged, expired, wrong-issuer and wrong-audience tokens, 401 versus 403, header stripping, management port | 17 of 17 (12 authentication, 5 routing) |
| Frontend | Unit tests, lint, type-check, production build, `npm audit --audit-level=high` | 29 of 29; lint, type-check and build pass; audit reports 0 vulnerabilities |
| Simulator | Scenario validation, plan determinism, physics, client | 72 of 72 |
| Consistency checks (offline unit tests) | The invariant-suite code itself | 3 of 3 |
| Contracts | 23 event schemas and examples, 9 OpenAPI specs, 16 simulator scenarios, 471 documentation links | All OK |

The Allocation algorithm is a pure function and the clock is injected everywhere time matters, so scheduler and expiry behaviour is testable without sleeping. The session state-machine test is generated from the transition table so the document and the code cannot drift.

### 15.2 Integration tests against a real running stack (no stubs)

- **Real flow** (12 steps): feeder, station, vehicles, two sessions through to COMPLETED, charger released, reservations and claims released, every Kafka event validated against its JSON Schema, event ids unique, one correlation id per session, no unpublished outbox rows. Passed on Minikube through the authenticated gateway (15 events, both sessions REQUESTED, RESERVED, CHARGING, COMPLETED).
- **Idempotency:** 42 duplicate messages re-published; nothing changed. Passed on Minikube.
- **Dead letters, gateway routing and trace:** a poisoned record reaches the `.dlq` topic and the partition keeps moving; every route reaches the right service; one trace id crosses seven services (18 spans on Minikube).
- **Dashboard validation:** all dashboard queries run against live Prometheus (69 of 69 on the container stack).

### 15.3 The invariant suite

Database-level checks read the authoritative databases directly for INV-1 to INV-7 and INV-9, claim and reservation release, duplicate incidents and stuck sessions (see section 9.7). It runs after every chaos kill and every outage demonstration.

### 15.4 Kubernetes smoke test (`bash scripts/k8s-smoke.sh`, 63 checks)

| Section | Checks |
|---|---|
| Deployment | Node Ready; the 13 Deployments Ready; all Pods Running; all Services ClusterIP; the persistent volumes Bound; requests, limits and the three probes present on every Deployment; Flyway applied and none failed in all seven databases; all 16 topics exist; Eureka lists the seven services and the gateway UP; the frontend serves and an unauthenticated API call is answered 401 |
| Database | Seven databases each owned by its own role; roles are plain login roles; each database has its own tables and migration history; no shared business table; the isolation matrix (7 allowed, 42 refused); an example refusal |
| Security | The 401, 403 and 200 cases, a tampered token, spoofed identity headers, actuator not routed, no NodePort, LoadBalancer or Ingress, and an informational cross-namespace probe |
| Communication | A session through the authenticated gateway reaches CHARGING; Allocation's REST client counter and Grid's server counter for the reserve call both rise; the reservation exists in Grid's database; the outbox row, the Kafka record with correlation id and `traceparent`, and Metering's row in its own database |

Final result of the latest run: **63 of 63**.

### 15.5 The resilience test (`python tests/k8s/resilience.py`, 30 checks)

Described in section 10.5: **30 of 30** on the final build.

### 15.6 CI

A GitHub Actions workflow defines jobs for contracts and documentation links, generated-dashboard drift, Compose validation, shell syntax, Kubernetes manifest validation (a drift check on the generated manifests, kustomize rendering, schema validation with kubeconform, no Secret objects, no NodePort or LoadBalancer), the nine Java modules, Python, the frontend, Docker image builds and a dependency review. **It has never been observed running**: the repository is private, no token was available in this environment, and no pushed commit is evidence that CI passed. The kubeconform step was not run locally. The first run happens with the merge.

---

## 16. Experiments and performance

The project defines six experiments: load, spike, stress, soak, chaos, and recovery and consistency. This section reports what was actually measured, honestly.

**Important caveats first.**

- Everything ran on one laptop: seven services, gateway, PostgreSQL, Kafka, Redis, Prometheus, Tempo, Grafana and the load driver together. The numbers describe this machine, not the architecture.
- The load driver is an open-loop Python generator (k6 is not installed).
- **All performance numbers below were measured on Docker Compose before gateway authentication existed.** They are not authenticated-stack numbers and not Kubernetes numbers, and they have not been repeated since.

### 16.1 Load (5, 10, 20, 30, 40 requests per second, 25 s per step, three repetitions)

Workload: `POST /api/v1/sessions` through the gateway on a fixture of 3,000 vehicles, 25 stations and 100 chargers, with a warm-up first.

| Offered rate (req/s) | Median p95 latency | Error rate across the 3 runs | Reading |
|---|---|---|---|
| 5 | 368 ms | 0, 0, 0 | Clean |
| 10 | 301 ms | 0, 0, 0 | Clean |
| 20 | 535 ms | 0, 0, 0 | No errors, but p95 exceeded 1 s in one run (2.7 s) |
| 30 | 22.6 s | 0.1 %, 61 %, 0 | Not repeatable |
| 40 | 21.9 s | 65 %, 67 %, 0 | Not repeatable |

Above about 20 requests per second the front door degrades sharply and the same step gave very different results between runs. The report gives the range, not one number.

### 16.2 Spike (5 to 25 requests per second for 20 seconds, then back to 5, three repetitions)

Intake behaviour ranged from rejecting 62 percent of the spike (502s) to absorbing it fully with a p95 of 8.5 s to absorbing it with a p95 of 0.37 s. Latency returned to its base level after the spike in every run (p95 114 to 340 ms). **One repetition admitted zero sessions** (900 accepted, all left WAITING); its cause is unresolved (candidates: stations taken offline between runs for lack of heartbeats, or leftover state from the previous run's cleanup), so repetitions were not fully independent.

### 16.3 Stress (10 requests per second steps until an objective is violated)

The maximum sustainable offered rate was **20 requests per second**; the first violation was at 30 (p95 1.6 s); at 40 the p95 was 14 s with 2.5 percent errors and only 19.6 requests per second achieved. One run.

### 16.4 Throughput by pipeline stage

Measured from the authoritative databases per run: intake (issued and acknowledged) tracks the offered rate until the knee; **admission to CHARGING stayed at roughly 0.5 to 1 session per second, about 70 sessions per run, whatever the offered load**, and everything else ended WAITING (retryable rejection, retried every 10 seconds). Kafka lag peaked on Allocation (33 to 121 messages) and stayed near zero elsewhere. No service was CPU-saturated. The likely first bottleneck is the admission path (Allocation's claim and reserve round trips and its retry queue) together with intake above 20 requests per second; this is an inference from stage rates and lag, not isolated by a profiler. Completion throughput was **not measured** (a charge outlasts every run window).

### 16.5 Chaos and recovery

See sections 10.4 and 10.5: every scenario that was run passed its invariant checks; the Kubernetes outage demonstration passed 30 of 30.

### 16.6 Soak

**Not run.** No six-hour soak has been executed and no shorter run is substituted for it. The resumable harness exists (`tests/performance/soak/runner.py`) but was not exercised on the authenticated stack.

### 16.7 What would settle the open questions

Repeat the load, spike and stress experiments on the authenticated stack (ideally on Kubernetes) with the spike anomaly investigated first; run the soak with checkpoints; and measure completion throughput with a window longer than a charge.

---

## 17. The story of the build, and lessons learned

GridPulse was built contract-first in layers, and most of what makes it trustworthy came from running it for real and fixing what broke. In order:

1. **Architecture and contracts first.** Before code: service boundaries, communication rules, data ownership, the consistency protocol, resilience defaults, nine invariants, OpenAPI specs for every service, JSON Schemas for 23 events, and twenty architecture decision records. A contract-change policy says nobody changes an API, event, topic, enum, state machine or invariant without a separate reviewed change and a green validator.
2. **Two developers in parallel.** Person 1 built Grid Capacity, Allocation and Charging Session; Person 2 built Vehicle, Station, Metering, Incident and Recovery, the simulator, the messaging library, Compose and the chaos tooling. Services were developed against stubs and example events, then joined.
3. **First real integration.** All seven real services were connected for the first time (no stubs). The real twelve-step workflow, idempotency and dead-letter verifiers were written, and a string of integration defects were found and fixed (for example a feeder lock taken after the read it was meant to protect, an expiry overflow, nested repository scanning, contract-shaped claim and reserve clients).
4. **Final completion.** Eureka and the gateway (correlation ids, rate limiting, circuit breakers, admin token), the React control center with unit and browser tests, four then six Grafana dashboards, distributed tracing, an upgrade of all modules to Boot 4.0.9, and the first load, spike and stress experiments and chaos kills.
5. **Final verification sprint.** An isolated test environment with guarded resets and deterministic fixtures; the three failing chaos scenarios repaired and re-run in containers; clean repeated benchmarks with per-stage throughput; dashboard queries classified and the one bad query fixed; tracing extended to service-to-service REST calls; the CI audit gate repaired (react-router).
6. **Rubric sprint.** Gateway JWT authentication and Kubernetes deployment, because the official rubric required both. Deployed to Minikube for real, with smoke and resilience tests.
7. **Merge and live demonstration.** Merged into `main` as `b62c080`, redeployed from `main`, and demonstrated live: charging, a grid derate, Kafka lag, a distributed trace, an Allocation outage and Pod self-healing.

### Defects found by running the system (not by reading it)

| Where | What was wrong | Found by |
|---|---|---|
| Grid | A new allocation round never reached Allocation, so sessions stayed WAITING forever after a Grid restart | A chaos kill |
| Allocation | After a restart the "unknown vehicle" grace counted the outage, rejecting requests for the wrong reason | A chaos kill |
| Station | The heartbeat detector's startup grace began at object creation, so on a slow start every station flapped offline | The station-kill scenario in containers |
| Platform | Service-to-service REST clients had no tracing, so traces broke at every REST hop | A trace check |
| Gateway | The gateway's own health probe was refused by its own security | Deploying to Kubernetes |
| Gateway | An unreachable backend was reported as 502 in some cases | The Kubernetes outage demo |
| Frontend | A routing library dependency had a high-severity advisory that would have failed CI (twice, once more after a new advisory appeared) | Running the CI steps locally |
| Compose and Kafka | A container advertised `localhost`, which on Windows resolves to IPv6 first and stalls | Chaos runs failing in seconds |
| Dashboards | One panel's query grouped by a label the metric did not have | Validating every panel against live Prometheus |
| Tooling | A kill command that matched its own shell; a host that slept during a long run; a port-forward whose unread output stalled it | The test runs themselves |

### Lessons

- **Verify by running.** Several correct-looking designs were wrong in practice, and a few "failures" were the test, not the system. Every failure was classified: application defect, harness defect, environment limitation, or unresolved.
- **Make state transitions and constraints the source of truth,** not application logic (unique indexes, CHECK constraints, partial indexes).
- **Idempotency everywhere** turns at-least-once delivery from a hazard into a non-event.
- **A fixed limit protects a shared resource;** time-to-live values bound every leak.
- **A cheap health check beats an expensive one,** especially on a loaded machine.
- **Never claim what was not run.** The project repeatedly separates "executed" from "reasoned".

---

## 18. Decisions, repository map, ownership and workflow

### 18.1 Architecture decision records

| ADR | Decision |
|---|---|
| 0001 | A monorepo, developed contract-first |
| 0002 | The technology baseline and version policy |
| 0003 | One PostgreSQL server; one database and role per service |
| 0004 | Grid capacity guarded by a per-feeder row lock, a counter and a CHECK |
| 0005 | Hybrid communication: three synchronous calls, everything else events |
| 0006 | Kafka at-least-once with idempotent consumers (no exactly-once claim) |
| 0007 | A transactional outbox with a polling publisher |
| 0008 | Metering on plain PostgreSQL with range partitioning |
| 0009 | Telemetry enters through Kafka from simulated devices |
| 0010 | Redis only for ephemeral, rebuildable state |
| 0011 | No authentication in the MVP (superseded by 0020) |
| 0012 | A small platform library, not a shared domain model |
| 0013 | One Kafka topic per aggregate stream, JSON without a schema registry |
| 0014 | Curtailment executes inside the Grid transaction |
| 0015 | Static Prometheus configuration and direct OTLP export (no Collector) |
| 0016 | JDBC and Flyway on Boot 4 (Person 2) |
| 0017 | Event time and startup grace |
| 0018 | An advisory lock for the outbox relay |
| 0019 | Align Person 1's services to Boot 4.0.9 and keep JPA |
| 0020 | Gateway JWT authentication and Kubernetes (Minikube) deployment |

Rule: decisions are append-only; to change one, add a new ADR that supersedes it.

### 18.2 Repository map

```
docs/            architecture (01-09), contracts (OpenAPI, event schemas, catalogs), services,
                 decisions (ADRs), development plans, experiments, progress and evidence, final reports
services/        the seven business services, each an independent Maven project
libs/            gridpulse-platform (infrastructure only) and gridpulse-test-support
infrastructure/  api-gateway, discovery-server, docker (compose), kafka, database init,
                 observability (prometheus, tempo, grafana), kubernetes (base and observability overlay)
simulator/       the Python domain simulator and its control API
frontend/        the React control center
tests/           integration, consistency, chaos, performance, k8s, common (auth and runtime helpers)
scripts/         stack, compose, infra, iso-env and k8s scripts; contract and dashboard validators; generators
.github/         the CI workflow
```

Conventions: JSON in camelCase; UUID identifiers; UTC timestamps; units in names (kW, kWh, percent, `...Sec`); paths under `/api/v1`; errors are RFC 9457 problem responses with a stable `code`; Conventional Commits with the service as scope; feature branches from `main`, pull requests, one review from the other developer.

### 18.3 Ownership and rules for working on it

Person 1 owns Grid Capacity, Allocation, Charging Session, the web library, the gateway and Eureka, Grafana infrastructure, the React app, CI, and consistency and load tests. Person 2 owns Vehicle, Station, Metering, Incident and Recovery, the simulator, the messaging library, Compose, tracing, and chaos, recovery and soak tooling. Rules the repository enforces: respect service ownership; never change a contract silently; no cross-service database access; only Grid commits capacity (Redis is never authoritative); do not claim tests passed unless they were run; update `docs/progress` after meaningful changes; keep documentation synchronised with behaviour; never commit secrets; no new infrastructure without an ADR.

---

## 19. Known limitations and what is not verified

**Not verified.**

- **GitHub Actions has never been observed.** The first run is the merge itself; the Kubernetes manifest job's schema-validation step was not run locally.
- **The six-hour soak was not run.**
- **Performance numbers predate authentication** and were measured on Compose; one spike repetition admitted zero sessions and is unexplained; no controlled before-and-after comparison of Allocation exists.
- **Grafana and Prometheus were not re-validated on Kubernetes** (memory), and Grafana screenshots were never captured.
- Docker Compose's full stack was not re-run after the authentication change (its configuration validates).
- The browser end-to-end test was not repeated after the move to react-router 7; the first real browser use happened in the live demonstration.
- NetworkPolicy enforcement by the cluster's network plugin was not proven.

**Design and operational limits.**

- One replica per service and one PostgreSQL, Kafka, Redis and Eureka node: when a service's only Pod restarts it is unavailable for roughly 40 to 110 seconds here; no high availability tested.
- Authentication is two environment-provisioned accounts, no token revocation before expiry, no login lockout, no TLS, and no identity provider; internal traffic is trusted and plain.
- Allocation does not see a charger's real-time occupancy: it relies on Station's claim as the authority, so under heavy contention many claims return 409; its retry queue ticks every 10 seconds and re-evaluates only a batch, so waiting requests are admitted slowly when capacity frees up without an event.
- The `Idempotency-Key` replay returns the resource in its current state, not a byte-identical stored response.
- Kafka producer spans are not emitted (the consumer span links through the stored `traceparent`).
- The contract change `DEADLINE_INFEASIBLE` in `charging.failed.reason` is deferred.
- The Simulation control screen does not work on Kubernetes; the frontend README is stale.
- On a 16 GB laptop the Kubernetes cold start takes 25 to 40 minutes and the observability overlay does not fit beside the core stack under load.

---

## 20. Operating it, and a glossary

### 20.1 Run it on Kubernetes (the evaluation deployment)

```
cp .env.example .env                     # first time; then set real values (never commit .env)
bash scripts/k8s-up.sh --build           # Docker Desktop must be running; first start is slow
bash scripts/k8s-status.sh               # everything Running 1/1

kubectl -n gridpulse port-forward svc/api-gateway 8080:8080     # the API   http://127.0.0.1:8080
kubectl -n gridpulse port-forward svc/frontend 5173:80          # the UI    http://127.0.0.1:5173
kubectl -n gridpulse port-forward svc/discovery-server 8761:8761
kubectl -n gridpulse port-forward svc/kafka 9092:9092           # only for the simulator
```

Log in at the UI as `admin` or `operator` (the passwords are `GRIDPULSE_ADMIN_PASSWORD` and `GRIDPULSE_OPERATOR_PASSWORD` in `.env`).

### 20.2 Check health and run the evidence

```
bash scripts/k8s-smoke.sh                  # 63 checks: deployment, database isolation, security, communication
python tests/k8s/resilience.py             # Allocation outage and Pod self-healing, 30 checks
GRIDPULSE_RUNTIME=k8s REAL_FLOW_SCENARIO=real-flow-gateway.json python tests/integration/real_flow.py
GRIDPULSE_RUNTIME=k8s python tests/integration/real_trace.py
GRIDPULSE_RUNTIME=k8s python tests/integration/real_idempotency.py
python scripts/validate-contracts.py       # contracts, schemas and documentation links
./mvnw -B verify                           # all Java modules with Testcontainers
```

Start a simulation from the simulator folder (after loading `.env` into the shell):
`python -m gridpulse_sim run scenarios/real-flow-gateway.json --out ../.run/demo/sim --drain-sec 90`.

### 20.3 Other ways to run

Development mode: `bash scripts/infra-up.sh` then `bash scripts/stack-up.sh --build --fast --gateway`, with the frontend by `npm run dev` in `frontend/`. Docker Compose: `bash scripts/compose-up.sh full --build` and `bash scripts/compose-up.sh down` (removes containers, keeps the volumes). Do not run Compose and Minikube application stacks at the same time on a 16 GB laptop.

### 20.4 Shut down safely

`bash scripts/k8s-down.sh` scales the applications to zero and stops Minikube, keeping all data. `bash scripts/k8s-down.sh --delete` deletes the `gridpulse` namespace (and its data). Neither touches Docker Compose or your other volumes.

### 20.5 Where to read more

`docs/final/EVALUATION-RUBRIC.md` (the five criteria with evidence), `docs/final/RUBRIC-DEMO-GUIDE.md` (a ten to fifteen minute demonstration), `docs/final/DEPLOYMENT-VERIFICATION.md`, `docs/final/KNOWN-LIMITATIONS.md`, `docs/architecture/05-consistency-and-transactions.md` (the most important design document), and `docs/decisions/` (the twenty ADRs).

### 20.6 Glossary

| Term | Meaning |
|---|---|
| Feeder | A shared electrical supply (a transformer line) with a fixed capacity in kW that many chargers draw from |
| Capacity, committed power | The feeder's limit, and the sum of what is currently granted against it |
| Reservation | Grid Capacity's promise of some kW to one session: HELD (30 s), CONFIRMED, or RELEASED |
| Claim | Station's exclusive hold on one physical charger for one session |
| Curtailment | Reducing or revoking reservations when capacity is lowered, inside one transaction |
| Allocation | The decision of which charger and how many kW a session should get |
| Session | One vehicle's charging request and its lifecycle (REQUESTED to COMPLETED) |
| Outbox | A table written in the same transaction as the state change, published to Kafka afterwards |
| Idempotent | Doing it twice has the same effect as once |
| Dead-letter topic (DLQ) | Where a message that can never be processed is parked so the partition keeps moving |
| Correlation id | An id carried by every request and event of one workflow (the session id for charging) |
| Trace id | The OpenTelemetry id that links every span of one request across services |
| Reconciliation | A periodic check that finds and repairs cross-service inconsistencies through the owners' APIs |
| Gateway | The single entry point: authentication, routing, rate limiting, circuit breakers |
| Eureka | The service registry the gateway and services use to find each other |
| KRaft | Kafka's built-in consensus mode (no ZooKeeper) |
| Pod, Deployment, Service | Kubernetes: a running container group; the controller that keeps it alive; the stable name in front of it |
| Minikube | A one-node local Kubernetes cluster |
| Rubric | The official evaluation criteria: deployment, database, communication, resilience, security |
| ADR | Architecture decision record: one significant, append-only decision |
| INV-1 to INV-9 | The nine invariants that must always hold (section 9) |
