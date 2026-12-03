# Open Decisions

Items that need a human decision or a fact that could not be verified during initialization. Nothing here is silently assumed: the "Default until decided" column is what documents and plans currently use. Resolve by writing an ADR (or amending one) and moving the row to "Resolved".

| ID | Question | Why it is open | Default until decided | Needed by | Decider |
|---|---|---|---|---|---|
| OD-00 | Do both developers accept ADR-0001..0015 as written? | Written by one session on behalf of both | Accepted provisionally | first sync (W1) | both |
| OD-01 | JDK: install JDK 21 locally or build with the installed JDK 25 using `release 21`? | Local machine has Java 25.0.2; brief and CI target 21 | Build with `maven.compiler.release=21`; CI uses JDK 21; install Temurin 21 to avoid "works on my JDK" | before SH-02 | each dev |
| OD-02 | Maven: install Maven 3.9+ or commit the Maven Wrapper per service? | Maven is not installed on the authoring machine | Wrapper (`mvnw`) committed in each service, so no global install needed | SH-02 | both |
| OD-03 | Boot/Cloud pair actually runs together (Eureka + Gateway WebFlux + Kafka + OTel) on Boot 4.0.9 / Cloud 2025.1.4 | Only artifact existence and BOM alignment were verified, not runtime behaviour | ADR-0002 set; SH-02 hello-world proves it | SH-02 (W1) | Person 1 |
| OD-04 | Repo access and branch protection: do both have push rights to `origin`? Protect `main` (PR + 1 review + CI)? | Needs GitHub settings; cannot be done from here | Assume yes; CONTRIBUTING describes the intended rules | W1 | both |
| OD-05 | Course submission requirements (deadline, report format, demo format, required diagram set, grading of experiments) | Unknown to the authoring session | 10-12 week plan, adjustable | W1 | both + instructor |
| OD-06 | Frontend charting/UI libraries | Not needed until W7 | React + TypeScript + Vite; library chosen by Person 1 at SH-08 | W6 | Person 1 |
| OD-07 | Python simulator Kafka client library (`confluent-kafka` needs wheels/librdkafka; `kafka-python-ng` is pure Python) | Not verified on Windows | decide at P2-07 by installing both and measuring | P2-07 | Person 2 |
| OD-08 | Dashboard live data: polling (2 s) vs SSE/WebSocket | Complexity vs polish | Polling | W7 | Person 1 |
| OD-09 | Default simulated-time speed for demos and experiments | Depends on measured ingest capacity | 60 for demos, per-experiment value recorded in the report | W5 | Person 2 |
| OD-10 | Soak test duration (e.g. 2 h vs 8 h vs overnight) | Depends on laptop availability and course expectations | 2 h smoke soak first, 8 h final | W9 | both |
| OD-11 | Whether to use Testcontainers Kafka image `apache/kafka` or the Confluent image, and whether Docker is available in CI | Not verified | `apache/kafka` (same as compose) | P2-03 | Person 2 |
| OD-12 | Static API key at the gateway as a stretch goal? | Scope | No auth (ADR-0011) | W10 | both |
| OD-13 | Redis host port clash (6379 used by another local project on the authoring machine) | Environment-specific | `REDIS_PORT` override in `.env` | n/a | each dev |
| OD-14 | Prism (`stoplight/prism`) image tag and its handling of relative `$ref`s into `common.yaml` for mocking | Not verified (no image pulled) | WireMock stubs written by hand if Prism fails | before first mock use (W2) | consumer of the mock |
| OD-15 | Confirm ADR-0019: Person 1's services moved to Boot 4.0.9 (JPA kept), added to the root build | Done by the integration engineer without Person 1 present | Accepted provisionally | next sync | both |

## Resolved
_None yet._

## 2026-11-14 implementation evidence

- OD-01: local JDK 25.0.2 builds with release 21; CI targets Java 21 but the drafted GitHub job has not run.
- OD-02: the root Maven wrapper is committed and used for local builds; no global Maven installation is required.
- OD-03: the four Person 2 services boot locally with Boot 4.0.9, Cloud 2025.1.4, Kafka and OpenTelemetry dependencies, with Eureka disabled. Gateway and enabled Eureka compatibility remain open for Person 1 integration; this does not close the whole decision.
- OD-07: the simulator uses `confluent-kafka` locally on Windows; see its `pyproject.toml` and tests.
- OD-13: the local `.env` uses Redis 6380 and PostgreSQL 5433 because other services occupy the defaults. This is a machine-specific configuration, not a change to the stack.
