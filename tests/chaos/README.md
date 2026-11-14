# Chaos experiments

Run only against the isolated local GridPulse stack. `python tests/chaos/chaos.py list` lists scenarios; `python tests/chaos/chaos.py run station-kill --dry-run` shows targets without acting. Process and infrastructure faults require `--confirm-destructive`; Kafka pause additionally requires `--allow-infra`. The harness validates process identity and targets the named GridPulse container, restores services or unpauses Kafka in its cleanup path, and writes JSON results under `tests/chaos/results/`. Review each result's checks, environment, timeline and error rather than relying only on its overall flag. Never point the harness at other projects.

| Scenario | Purpose |
|---|---|
| `station-kill` | Restart Station during traffic; check liveness, claims and blast radius. |
| `metering-kill` | Check backlog, drain and telemetry accounting after Metering restart. |
| `incident-kill` | Check event-time incident recovery after Incident restart. |
| `kafka-pause` | Observe outbox and recovery across a temporary broker pause. |
| `duplicate-delivery` | Replay events and check idempotent effects. |
| `out-of-order` | Check shuffled readings and stale station events. |
| `consumer-resume` | Exercise an isolated Kafka topic and group across a consumer crash. |
| `allocation-harness` | Requires Person 1 Allocation and a restart command; otherwise pending. |

Example: `python tests/chaos/chaos.py run station-kill --duration-sec 20 --confirm-destructive`. Follow each destructive run with `python tests/integration/p2_smoke.py`. The local stand-alone environment uses Person 1 stubs; those results do not verify the real services. See [progress](../../docs/progress/person2-status.md) for observed outcomes and committed evidence.
