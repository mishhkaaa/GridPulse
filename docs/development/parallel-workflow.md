# Parallel Development Workflow

Goal: two developers work independently for weeks and integrate with few surprises. The mechanism is **contract-first development + small PRs + scheduled integration checkpoints**.

## 1. Git workflow (simplified trunk-based)
- `main`: always green and deployable-to-dev. **Protected** (needs PR, 1 approval from the other developer, passing CI) - see OD-04.
- Work branches: `feature/<area>-<short-desc>` (e.g. `feature/grid-reservation-core`), created from latest `main`, short-lived (target <= 3 days, <= ~400 changed lines). Personal long-lived `dev/personN` branches are **not** used: they hide integration problems. Contract changes: `feature/contract-<topic>`. Experiments: `feature/exp-<n>-<desc>`.
- Integration branches `integration/icN` only when a checkpoint needs a coordinated multi-service fix; deleted after merge **by the owner after both agree** (never force-pushed, never deleted without permission).
- Never force-push shared branches. Rebase your own feature branch onto `main` before opening the PR; if it is already reviewed, merge `main` into it instead of rebasing.
- Commits: [Conventional Commits](https://www.conventionalcommits.org/) with scope = service: `feat(grid): add reservation confirm`, `fix(station): release claim on duplicate event`, `docs(contracts): ...`, `test(consistency): ...`, `chore(ci): ...`. Details in [CONTRIBUTING.md](../../CONTRIBUTING.md).

## 2. Ownership and review

| Path | Owner (may edit freely) | Needs other's approval |
|---|---|---|
| `services/{grid-capacity,allocation,charging-session}-service/**` | Person 1 | review by P2 |
| `services/{vehicle,station,metering,incident-recovery}-service/**`, `simulator/**` | Person 2 | review by P1 |
| `libs/gridpulse-platform/.../web/**` | Person 1 | P2 review |
| `libs/gridpulse-platform/.../messaging/**` | Person 2 | P1 review |
| `docs/contracts/**`, `infrastructure/kafka/**`, `docs/architecture/05-*`, `docs/decisions/**` | proposer | **always** other developer |
| `infrastructure/{api-gateway,discovery-server,observability}/**`, `.github/**`, `frontend/**` | Person 1 | P2 review |
| `infrastructure/docker/**`, `scripts/**` (except validators), `tests/chaos/**` | Person 2 | P1 review |
| `tests/{consistency,performance,integration,contract}/**` | Person 1 (P2 for `recovery/` and `soak/`) | other reviews |
| `docs/progress/personN-status.md` | that person | - |
| `docs/progress/project-status.md`, `integration-status.md` | both (P1 owns upkeep) | - |

`.github/CODEOWNERS` (create at SH-10 when real GitHub handles are known; not created now because they are unknown) mirrors this table. **Do not modify the other person's files without agreement**; if you find a bug in their area, open an issue or a draft PR targeting their branch and tell them.

## 3. Merge-conflict prevention
1. Directory ownership above (services are disjoint trees).
2. Shared files are few and append-oriented: `prometheus.yml`, gateway routes, `topics.tsv`, `docker-compose.yml`, `docs/progress/*`. Edit them in tiny PRs and merge fast.
3. Per-person progress files are separate (`person1-status.md` / `person2-status.md`) so status updates never conflict.
4. Generated/catalog docs have a single source (schemas); never hand-edit the generated tables of the event catalog separately.
5. Rebase/merge `main` daily.

## 4. Contract-first loop
1. Need a new field/endpoint/event? Open `feature/contract-*`, change OpenAPI/schema/example, run `python scripts/validate-contracts.py`, request review ([policy](../contracts/contract-change-policy.md)).
2. After merge, the producer implements, the consumer codes against the merged contract and the mock.
3. Both add/adjust tests that reference the schema (SchemaAssertions helper).

## 5. How to develop without waiting (mocks and stubs)

| Situation | Technique |
|---|---|
| Need a REST service that is not ready | Run a mock from its OpenAPI: `docker run --rm -p 4010:4010 -v "$PWD/docs/contracts:/contracts" stoplight/prism:5 mock -h 0.0.0.0 /contracts/openapi/<svc>.yaml` (Prism; image tag and `$ref` handling to be verified at first use - OD-14), and point `<svc>.base-url` at `http://localhost:4010`. For failure injection use WireMock in tests. |
| Need events from a service that is not ready | Publish the example JSON from `docs/contracts/events/examples/` to the topic with a script (`kafka-console-producer` in the Kafka container), keyed per the catalog. Vary ids by templating. |
| Need to emit events others consume | Validate with `SchemaAssertions` in your tests; the consumer's fixtures are the same example files. |
| Need only part of the system | Compose profiles (`infra`, `obs`), start only the services you need in the IDE. Typical subsets: P1 Grid work = infra only; P1 Allocation = infra + Grid + mocks for Station; P2 Metering = infra + simulator. |
| Contract changes while mocking | Mocks read the spec directly - no regeneration step. |

## 6. Dependency graph (build/coordination order)

```mermaid
flowchart LR
  C[Contracts + infra\nthis repo, done] --> P3[P2-03 messaging lib]
  C --> P03[P1-03 web lib]
  C --> P01[P1-01/02 Grid core]
  C --> V[P2-01 Vehicle]
  P3 --> G4[P1-04 Grid events]
  P3 --> S2[P2-02 Station]
  P3 --> SES[P1-06 Session]
  V --> A9[P1-09 Allocation read models]
  S2 --> A11[P1-11 Allocation orchestration]
  P01 --> A11
  G4 --> A11
  A11 --> SES8[P1-08 Session confirm]
  S2 --> P04[P2-04 Station liveness]
  M5[P2-05 Metering ingest] --> M6[P2-06 progress]
  SIM7[P2-07 simulator core] --> SIM8[P2-08 physics + telemetry]
  M6 --> SES8
  SIM8 --> IC2((IC2 e2e happy path))
  SES8 --> IC2
  A11 --> IC2
  IC2 --> EXP[Experiments 1-6]
```

Anything with no incoming arrow from the other person's box (V, P01, M5, SIM7, P3, P03) can start on day 1. Cross-person arrows are all backed by a contract + mock (see the "needs" tables in the two plans).

## 7. Integration checkpoints (details in [integration-plan](integration-plan.md))
IC1 (end W4) infra + 4 services standalone; IC2 (end W7) end-to-end happy path; IC3 (end W8) failure flows; IC4 (end W11) experiments complete. Cadence also: **daily** `git fetch && merge main`, **twice weekly** 20-minute sync, **weekly** update of `docs/progress/*`.

## 8. CI requirements (every PR)
`contracts-and-infra` job (validate-contracts, compose config, shell syntax) - exists now. Each service adds a job (path-filtered): `mvn -B verify` including Testcontainers tests (needs Docker on the runner; GitHub-hosted Ubuntu runners provide it - to be confirmed on first run). Simulator job: `pytest`. Frontend: `npm ci && npm run build && npm test`. A PR cannot merge with a red job; tests are never skipped to pass.

## 9. Local run-subset workflow
`cp .env.example .env` -> `scripts/infra-up.sh` -> start only your services -> `scripts/infra-up.sh obs` when you need Grafana/Tempo. Stop everything: `scripts/infra-down.sh`. See [local-setup](local-setup.md).

## 10. Pull request checklist
Linked task ID; what/why; contract changes flagged (label `contract`); tests added and **actually run** (paste command + result summary); metrics/logging considered; docs updated; progress file updated; no secrets; scope is one task.
