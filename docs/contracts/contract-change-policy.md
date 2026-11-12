# Contract Change Policy

Contracts = (1) OpenAPI files, (2) event JSON Schemas + [event-catalog](event-catalog.md), (3) Kafka topic list (`infrastructure/kafka/topics.tsv`), (4) database ownership/outbox DDL conventions in [04](../architecture/04-data-architecture.md), (5) simulator scenario schema, (6) the state machine and invariants in [05](../architecture/05-consistency-and-transactions.md). They are the only coupling between the two developers, so they change only through review.

## 1. Rules
1. **Contract-first:** change the contract file *before* the code. A PR that changes behaviour visible across a service boundary without changing the contract is rejected.
2. **Only the owner proposes changes** to a contract; the **other developer must approve** (CODEOWNERS enforces review on `docs/contracts/**`, `infrastructure/kafka/**`, `docs/architecture/05-*`). The owner of an API/event is the producing service's owner (see catalog).
3. **No silent edits.** Do not hand-edit generated parts of the catalog independently of schemas (the schema wins).
4. A contract PR contains: the spec/schema change, updated example(s), updated catalog/doc text, `scripts/validate-contracts.py` passing, and a note in `docs/progress/integration-status.md` listing affected consumers.
5. Never change a contract and a consumer's implementation of it in the same PR unless the consumer is the same developer **and** the other developer has approved the contract part first (use two commits).

## 2. Compatibility classes

| Change | Class | Procedure |
|---|---|---|
| Add optional response field / optional event payload field | Compatible | Same `schemaVersion`/`v1`. Consumers already ignore unknown fields. Producer may ship first. |
| Add new endpoint, new event type, new enum value **in an output** | Compatible* | Announce in PR; *consumers must treat unknown enum values defensively (log + ignore/DLQ per rule)* - so add the consumer tolerance before the producer starts sending it. |
| Add required request field, remove/rename field, change type/unit/semantics, narrow an enum, change partition key, change topic | **Breaking** | New version: event `schemaVersion: 2` (new schema file `*.v2.schema.json`) published **in parallel** (both) until all consumers migrate, then v1 removed by a later PR; API `/api/v2/...` alongside v1. Record an ADR. |
| Change invariant / state-machine transition | Breaking (semantic) | ADR + update of 05 + both developers' sign-off + new/changed consistency tests |

## 3. Process
1. Open a PR from `feature/contract-<topic>` to `main` labelled `contract`.
2. Owner fills the PR checklist (CONTRIBUTING.md): consumers affected, compatibility class, migration plan, example updated, validation run.
3. Other developer reviews within 1 working day (Slack/Discord ping). Disagreement -> discuss; unresolved -> note in `docs/decisions/open-decisions.md` and keep old contract.
4. Merge to `main` **before** either side merges dependent code; both then rebase.
5. Update `docs/progress/integration-status.md` (contract version table).

## 4. Event schema evolution details
- Producer validates outgoing payloads against its schema in unit tests (every event type has a test building the payload and validating against the JSON Schema file path in `docs/contracts/events/schemas`).
- Consumers are **tolerant readers**: ignore unknown fields; missing optional fields get defaults; unknown required values -> DLQ with reason, never crash-loop.
- `schemaVersion` is an integer in every envelope; consumers branch on it. A consumer that sees a higher version than it supports sends it to the DLQ (`x-dlq-reason=UNSUPPORTED_VERSION`) rather than guessing.
- Deprecation: a deprecated event/endpoint stays for at least one integration checkpoint after all consumers migrate.

## 5. Mocks
When a contract changes, the owner regenerates/refreshes mock fixtures (if any) in the same PR so the other developer's mock-based development keeps working.
