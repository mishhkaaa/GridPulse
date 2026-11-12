# Testing Strategy

Rule zero: **never claim a test passed unless it was executed and you saw the result.** Report commands and outcomes in PR descriptions and progress files.

## 1. Pyramid

| Level | Tools | Scope | Where | Runs |
|---|---|---|---|---|
| Unit | JUnit 5, Mockito, AssertJ; pytest for Python | pure logic: algorithm, transition function, curtailment arithmetic, validators, physics | `services/*/src/test`, `simulator/tests` | every build, < 1 min per service |
| Service integration | Spring Boot Test + **Testcontainers** (PostgreSQL 17, Kafka `apache/kafka`, Redis), WireMock for outbound HTTP | one service with real DB/Kafka: repositories, concurrency, outbox, consumers, idempotency, failures | `services/*/src/test/.../it` | CI and locally (needs Docker) |
| Contract | JSON Schema validation (jsonschema in CI; `SchemaAssertions` in Java), OpenAPI validation, response-schema assertions | event payloads and API responses match [contracts](../contracts/api-catalog.md); DB role isolation | `tests/contract`, `scripts/validate-contracts.py` | CI |
| Cross-service integration | pytest + httpx (+ Kafka client) against running stack | scenarios in [integration-plan §3](integration-plan.md) | `tests/integration` | at checkpoints and nightly-ish by hand |
| Consistency | invariant checkers over public APIs + concurrency drivers | INV-1..9 | `tests/consistency` | integration + experiments |
| Performance | k6 | Experiments 1-3 | `tests/performance` | by hand |
| Soak / chaos | simulator + scripts | Experiments 4-5 | `tests/performance/soak`, `tests/chaos` | by hand |

## 2. Required tests by concern (checklist for any service)
1. **Concurrency** where state is shared (reservation, claim, transition): N threads, assert invariants, repeat in a loop.
2. **Idempotency**: same request/event twice (and concurrently) = one effect.
3. **Failure injection**: dependency timeout/5xx/open circuit; DB constraint violation; Kafka outage with outbox.
4. **Crash recovery**: kill between commit and publish; restart; effects happen exactly-once-observable.
5. **Schema conformance**: every published event validated against its JSON Schema; every API response against OpenAPI.
6. **State machine**: generated exhaustive table test (Session).
7. **Time**: clock injected; no `Thread.sleep` for correctness (use Awaitility with timeouts).
8. **Determinism** (simulator): same seed -> same action-plan hash.

## 3. Test data
Use factories with explicit seeds; event fixtures come from `docs/contracts/events/examples` (single source) with ids replaced per test. Never depend on test order. Testcontainers instances are per test class (or reused via singleton container pattern for speed).

## 4. Coverage and quality gates
No numeric project-wide target (avoid gaming). Required: Allocation algorithm >= 90 % branches; Session transition function and Grid reservation logic fully branch-covered; every bug fix adds a regression test. CI fails on any failing test; flaky tests are fixed or quarantined with an issue within a day, never ignored.

## 5. Running tests
```bash
python scripts/validate-contracts.py                     # contracts + doc links
cd services/<svc> && ./mvnw -B verify                    # unit + integration (Docker required)
cd simulator && python -m pytest                         # simulator
cd tests/integration && python -m pytest                 # needs the stack running
```
(Service and harness commands become real when those projects exist; today only the first line is runnable and has been executed.)

## 6. CI job template for a service (copy into `.github/workflows/ci.yml` when the service exists)
```yaml
  grid-capacity-service:
    runs-on: ubuntu-latest
    if: ${{ github.event_name == 'push' || true }}   # path filtering via dorny/paths-filter or separate workflow files
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: "21", cache: maven }
      - run: ./mvnw -B -f services/grid-capacity-service/pom.xml verify
```
Action versions above are illustrative and must be checked when added (not verified now).
