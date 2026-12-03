# Contract proposals CP-1 and CP-2 (from integration sprint 1)

Process: [contract-change-policy](../contract-change-policy.md). Both developers authorised the final-completion branch (`feature/gridpulse-final-completion`); the contract edit and the producer edit are separate commits.

## CP-2: optional `attempt` on `allocation.created`: APPLIED

- **Why necessary (a real defect, not cosmetics):** Charging Session reads `payload.attempt` from `allocation.created` to discard allocations of a superseded round. The schema had no such field, so the value always defaulted to 1. After a session lost its allocation (attempt 2), the fresh `allocation.created` would have looked like round 1 and been discarded as stale.
- **Change:** optional integer `attempt >= 1` in `allocation.created.v1` payload; absent means 1. Class: *compatible* (optional output field; consumers are tolerant readers). Same `schemaVersion` 1.
- **Files:** `docs/contracts/events/schemas/allocation.created.v1.schema.json`, `docs/contracts/events/examples/allocation.created.v1.example.json`, `docs/contracts/event-catalog.md`; producer `AllocationEventPublisher.publishAllocationCreated` (+`AllocationService`). Consumer (Session) already reads it.
- **Verification:** `python scripts/validate-contracts.py` OK; the real-flow verifier validates every emitted event against the updated schema.

## CP-1: `DEADLINE_INFEASIBLE` in `charging.failed.reason`: NOT APPLIED (deferred)

- **Situation:** when Allocation rejects finally with `DEADLINE_INFEASIBLE`, Session fails the session with `reason=ALLOCATION_ATTEMPTS_EXHAUSTED`. This is lossy, not incorrect.
- **Why deferred:** adding an enum value to an *output* is compatible only after every consumer tolerates unknown values (policy section 2). The consumers of `charging.failed` include Person 2's Incident and Metering services; their tolerance has not been verified, and the specific cause is still available in the stream as `allocation.rejected.reason = DEADLINE_INFEASIBLE` for the same session. The benefit does not justify the cross-owner risk.
- **If revisited:** first verify (or add) tolerant-reader behaviour in the Person 2 consumers, then a `contract` PR adding the enum value, then the Session mapping change in a second commit.
