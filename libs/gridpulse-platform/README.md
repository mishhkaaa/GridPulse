# gridpulse-platform

Infrastructure-only shared code ([ADR-0012](../../docs/decisions/0012-platform-starter-not-domain-library.md)). **No domain types, no event DTOs.** Spring Boot auto-configuration: add the dependency and the beans below appear.

| Package | Owner | Contents |
|---|---|---|
| `messaging` | Person 2 | `EventEnvelope`, `EventCodec`, `OutboxWriter`, `OutboxRelay`, `EventProcessor` (idempotent consumer), `DlqPublisher`, Kafka error handler (retry 3x then `<topic>.dlq`), `RetentionJobs` |
| `web` | Person 1 (**provisional implementation by Person 2**, replace freely - task P1-03) | `ErrorCode`, `ApiException`, `GlobalExceptionHandler` (RFC 9457 problem+json), `CorrelationIdFilter`, `IdempotencyStore` |

Companion module `libs/gridpulse-test-support` (test scope only): shared Testcontainers, `SchemaAssertions` (validates events against `docs/contracts/events/schemas`), `EventFixtures` (examples with fresh ids), `KafkaTestClient`.

## Per-service tables (each service owns its own copy, in its own migration)
See `src/test/resources/db/migration/V1__platform_tables.sql` for the reference DDL of `outbox_events`, `processed_events`, `idempotency_keys`. Note: `outbox_events.payload` stores the **complete envelope** JSON; `headers` stores `traceparent` and `x-correlation-id`.

## Usage
```java
// producer: same transaction as the state change (Propagation.MANDATORY - fails loudly otherwise)
@Transactional
void register(...) {
    jdbc.sql("INSERT INTO vehicles ...").update();
    writer.write(Topics.VEHICLE, vehicleId.toString(), codec.create("vehicle.registered", "Vehicle Service", "Vehicle", vehicleId, null, payloadRecord));
}

// consumer: dedupe + effect in ONE transaction; offsets are acked by the listener container afterwards
@KafkaListener(topics = "gridpulse.session.events.v1", groupId = "station-service")
void on(ConsumerRecord<String, String> rec) {
    processor.process("station-service", rec.value(), env -> { /* apply effect using jdbc */ });
}
```
Required service configuration: `spring.kafka.producer.acks=all`, `spring.kafka.producer.properties.enable.idempotence=true`, `spring.kafka.consumer.enable-auto-commit=false`, `spring.kafka.listener.ack-mode=record`, `spring.kafka.consumer.auto-offset-reset=earliest`, `spring.task.scheduling.pool.size>=4`, optional `gridpulse.outbox.{enabled,batch-size,poll-ms,send-timeout-ms}`.

## Guarantees and deviations from the design docs
- At-least-once, ordered per key. The relay holds a transaction-level **advisory lock** instead of `FOR UPDATE SKIP LOCKED` (documented amendment to ADR-0007): exactly one relay publishes at a time, so a second instance can never overtake a row of the same key. Throughput is bounded by one relay per database, which is far above what the MVP needs.
- Metrics: `gridpulse_outbox_pending`, `gridpulse_outbox_oldest_age_seconds`, `gridpulse_outbox_published_total`, `gridpulse_outbox_publish_failures_total`, `gridpulse_events_duplicate_total`, `gridpulse_dlq_messages_total{topic}`, `gridpulse_event_processing_seconds{eventType}`.

## Tests (executed)
`../../mvnw -pl libs/gridpulse-platform -am verify` - 16 integration tests against real PostgreSQL 17 and Kafka (Testcontainers): atomicity/rollback, per-key order, republish after simulated relay crash absorbed by the consumer, concurrent duplicate delivery, failed handler rolls back the processed mark, poison message to DLQ without blocking the partition, transient failure retried then dead-lettered, problem+json format, correlation id, idempotency keys incl. 20-way concurrency.
