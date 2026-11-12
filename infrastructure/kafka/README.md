# Kafka

`topics.tsv` is the **authoritative topic list** (name, partitions, retention); `create-topics.sh` creates them idempotently from the `kafka-init` container. Adding or changing a topic is a contract change ([policy](../../docs/contracts/contract-change-policy.md)) and must match [event-catalog §2](../../docs/contracts/event-catalog.md).
