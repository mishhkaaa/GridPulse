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

Append `--grafana-annotations` with `GRAFANA_ADMIN_PASSWORD` set in the environment to record timeline marks in local Grafana. The result notes whether each annotation was created or remains pending; credentials are never included in the result.

Earlier versions of `out-of-order` left synthetic sessions open. For a specific retained result, `python tests/chaos/chaos.py cleanup-synthetic tests/chaos/results/<timestamp>-out-of-order.json --dry-run` previews cleanup. Add `--confirm-destructive` to publish a synthetic terminal event and resolve matching test incidents. The command checks the result is from a stub-backed out-of-order scenario, verifies the stub owns port 8085, requires the Session API to return 404, verifies the 120 readings belong to one charger, and waits for both consumers to drain. It refuses other result paths and never deletes database rows. Do not use it against real services.

For a failed zero-reading fixture that already received a terminal event, `cleanup-failed-synthetic RESULT --session-id UUID --charger-id UUID --dry-run` additionally checks that the missing session and charger are absent from owner APIs, the Metering row is finalized with the fixture's 500 kWh sentinel in the test window, and the matching incident opened during that run. It resolves only that incident after `--confirm-destructive`. Both cleanup commands are limited to the isolated local stub environment.
