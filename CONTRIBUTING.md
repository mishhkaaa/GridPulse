# Contributing to GridPulse

Two developers, one monorepo, contracts as the integration surface. Full rationale: [docs/development/parallel-workflow.md](docs/development/parallel-workflow.md).

## Branches
- `main` is protected: pull request + approval from the **other** developer + green CI (configure on GitHub - open decision OD-04).
- Create work branches from fresh `main`: `feature/<area>-<desc>`, `fix/<area>-<desc>`, `feature/contract-<topic>`, `feature/exp-<n>-<desc>`, `integration/ic<N>` (only when a checkpoint needs coordinated fixes).
- Keep branches short-lived (<= 3 days, small diffs). Do not use long-lived personal branches.
- **Never force-push shared branches and never delete branches without the other person's agreement.** Rebase your own unpublished feature branch freely; once reviewed, merge `main` into it instead.

```bash
git switch main && git pull --ff-only
git switch -c feature/grid-reservation-core
# ... work, commit small ...
git fetch && git merge origin/main      # daily
git push -u origin feature/grid-reservation-core   # then open a PR
```

## Commits
[Conventional Commits](https://www.conventionalcommits.org/): `type(scope): summary` - types `feat fix docs test refactor chore perf ci`; scopes = `vehicle station grid allocation session metering incident gateway discovery simulator frontend platform contracts infra docs`. Imperative, <= 72 chars, body explains why. Reference the task: `Refs: P1-02`. No secrets, no generated binaries, no `.env`.

## Pull requests
Template (paste into the PR description):
```
Task: P?-?? / SH-??        Type: feat|fix|docs|contract
What/why:
Contract changes: none | yes (label `contract`, consumers affected: ...)
Tests added/changed and how I ran them (command + result summary):
Docs/progress updated: yes/no (which)
Risks / follow-ups:
```
Rules: one task per PR; draft PR early for risky work; reviewer responds within one working day; resolve comments before merge; squash-merge with a conventional title; the author never merges their own unreviewed PR.

## Review
Reviewer checks: contract compliance, invariants ([docs/architecture/05](docs/architecture/05-consistency-and-transactions.md)), service ownership boundaries (no cross-DB access, no shared domain classes), idempotency and failure paths, tests really cover concurrency/failure, observability (metrics/logs), docs updated, no secrets. Ownership/reviewer table: [parallel-workflow §2](docs/development/parallel-workflow.md).

## Changing a contract (OpenAPI, event schema, topic, enum, invariant, state machine)
Separate `contract` PR first; follow [contract-change-policy](docs/contracts/contract-change-policy.md); run `python scripts/validate-contracts.py`; the other developer approves; then implement.

## Conflicts
Resolve locally by merging `main` into your branch, rerun tests, push. For shared files (`prometheus.yml`, compose, gateway routes, `topics.tsv`) keep PRs tiny and merge promptly. If a conflict involves the other person's code, ask them.

## CI
Every PR must pass: contract/doc/compose/shell checks (exists), plus per-service build+test jobs (added with each service). Never disable or skip tests to get green.

## Integration cadence
Daily merge of `main`; two short syncs per week; weekly progress update in `docs/progress/`; checkpoints IC1-IC4 ([integration-plan](docs/development/integration-plan.md)).

## Local development
[docs/development/local-setup.md](docs/development/local-setup.md). Copy `.env.example` to `.env`; never commit `.env`.
