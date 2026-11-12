# Risk Register

Likelihood (L) and impact (I): 1 low - 3 high. Score = L x I. Review weekly; update the status column.

| ID | Risk | L | I | Score | Mitigation | Trigger / early signal | Owner |
|---|---|---|---|---|---|---|---|
| R-01 | Spring Boot 4.0.9 / Cloud 2025.1.4 components do not work together at runtime (new major version, sparse docs) | 2 | 3 | 6 | SH-02 hello-world gate in W1; fallback to Boot 3.5.x + Cloud 2025.0.x via ADR (contracts unaffected) | any startup/autoconfig failure in SH-02 | P1 |
| R-02 | Outbox library (P2-03) late or buggy; everyone depends on it | 2 | 3 | 6 | front-loaded W1-3; interfaces agreed day 1; P1 uses local `OutboxWriter` meanwhile | no stable API by end W2 | P2 |
| R-03 | Over-allocation bug in Grid under concurrency | 1 | 3 | 3 | row lock + CHECK + audit + TC-G-01 early (W3) and in loop | TC-G-01 flaky | P1 |
| R-04 | Feeder row lock limits throughput; stress test breaks early | 2 | 2 | 4 | measure `lock_wait`; shorten TX; document as finding; shard feeders (stretch) | p95 reservation latency climbs while CPU low | P1 |
| R-05 | Laptop RAM (16 GB) exhausted by 9 JVMs + infra + browser | 3 | 2 | 6 | JVM `-Xmx`, compose `mem_limit`, run subsets, `obs` profile on demand; stress/soak run with minimal services | swap use, OOM kills | both |
| R-06 | Windows/Git Bash/Docker friction (path mangling, line endings, port clashes) | 3 | 1 | 3 | local-setup troubleshooting; `.gitattributes` (present: `*.sh` forced to LF); WSL as fallback | script failures on one machine only | both |
| R-07 | Kafka/consumer misconfiguration causes duplicate storms or stuck partitions (poison messages) | 2 | 2 | 4 | DLQ after 3 tries, manual ack, idempotency tests, lag alerts | lag grows with no load | P2 |
| R-08 | Simulator too slow or non-deterministic, blocking experiments | 2 | 2 | 4 | pure seeded plan; determinism test; start W5 against mocks | plan hash differs | P2 |
| R-09 | Experiments yield noisy or non-reproducible results on a laptop | 3 | 2 | 6 | fixed environment checklist, warm-up, repeat 3x, report variance, no other apps running, record machine state | high run-to-run variance | both |
| R-10 | Scope too large for 12 weeks (plan has ~0 slack) | 3 | 3 | 9 | scope-cut order in roadmap §4; re-estimate W2/W5; MVP first | velocity < 80 % of plan by W4 | both |
| R-11 | Integration surprises discovered late | 2 | 3 | 6 | contracts + mocks, IC1-IC4, harness from W6 | IC1 slips | both |
| R-12 | Contract drift between the two developers | 2 | 3 | 6 | contract policy, CI validation, CODEOWNERS | PR touching contracts without review | both |
| R-13 | One developer unavailable (illness/exams) | 2 | 3 | 6 | docs are the source of truth; weekly status files; services documented; cross-reviews keep both informed | missed two syncs | both |
| R-14 | Tracing across Kafka/outbox harder than expected | 2 | 1 | 2 | worth only the trace continuity; fall back to correlationId logs | SH-05 over 4 d | P2 |
| R-15 | Time-model confusion (sim time vs wall-clock TTLs) causes flaky scenarios | 2 | 2 | 4 | A-3 documented; simulator maps deadlines; scenario timing review | reservations expiring in tests at high speed | P2 |
| R-16 | Telemetry volume overwhelms PostgreSQL (Metering) | 2 | 2 | 4 | batch insert, partitions, rate-limited progress; ADR-0008 revisit | ingest lag growth in Exp 3 | P2 |
| R-17 | Testcontainers/Docker unavailable in GitHub Actions or slow | 1 | 2 | 2 | verify on first service CI run; fall back to service containers in workflow | CI job fails to start containers | P1 |
| R-18 | Secrets committed accidentally | 1 | 2 | 2 | `.gitignore`, `.env.example` only, review checklist | `git status` shows `.env` | both |
