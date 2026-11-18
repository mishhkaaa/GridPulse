package com.gridpulse.grid.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** Idempotent consumer deduplication record. */
@Entity
@Table(name = "processed_events")
public class ProcessedEvent {

    @EmbeddedId
    private ProcessedEventId id;

    @Column(name = "processed_at", nullable = false, updatable = false)
    private Instant processedAt = Instant.now();

    protected ProcessedEvent() {}

    public ProcessedEvent(String consumer, UUID eventId) {
        this.id = new ProcessedEventId(consumer, eventId);
        this.processedAt = Instant.now();
    }

    public ProcessedEventId getId() { return id; }
    public String getConsumer() { return id.getConsumer(); }
    public UUID getEventId() { return id.getEventId(); }
    public Instant getProcessedAt() { return processedAt; }

    @Embeddable
    public static class ProcessedEventId implements java.io.Serializable {
        @Column(name = "consumer") private String consumer;
        @Column(name = "event_id") private UUID eventId;

        public ProcessedEventId() {}
        public ProcessedEventId(String consumer, UUID eventId) {
            this.consumer = consumer;
            this.eventId = eventId;
        }
        public String getConsumer() { return consumer; }
        public UUID getEventId() { return eventId; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ProcessedEventId that)) return false;
            return java.util.Objects.equals(consumer, that.consumer) && java.util.Objects.equals(eventId, that.eventId);
        }
        @Override public int hashCode() { return java.util.Objects.hash(consumer, eventId); }
    }
}
