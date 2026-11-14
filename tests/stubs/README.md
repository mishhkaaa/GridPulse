# Person 1 stubs

`p1_stubs.py` provides local Grid and Session endpoints and drives the real Station claim API for Person 2's standalone smoke and chaos tests. It uses a fixed grant and simplified behavior; it does not implement the real allocation queue, reservation TTL, capacity algorithm, transactional outbox, or transition history. These are test doubles, not evidence of Person 1 implementation correctness. Use `scripts/p2-up.sh --fast` to start them with the local stack; see the [handoff](../../docs/development/person2-handoff.md).
