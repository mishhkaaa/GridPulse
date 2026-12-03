package com.gridpulse.grid.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Transactional outbox entry — written in the same DB transaction as business state changes.
 * Doc: docs/architecture/05-consistency-and-transactions.md §6
 */
@Entity
@Table(name = "outbox_events")
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, unique = true)
    private UUID eventId;

    @Column(name = "topic", nullable = false)
    private String topic;

    @Column(name = "event_key", nullable = false)
    private String eventKey;

    @Column(name = "event_type", nullable = false)
    private String eventType;

    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    @org.hibernate.annotations.ColumnTransformer(write = "cast(? as jsonb)") // bind the String as jsonb (a plain varchar bind is rejected by PostgreSQL)
    private String payload;

    @Column(name = "headers", nullable = false, columnDefinition = "jsonb")
    @org.hibernate.annotations.ColumnTransformer(write = "cast(? as jsonb)") // bind the String as jsonb (a plain varchar bind is rejected by PostgreSQL)
    private String headers = "{}";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "published_at")
    private Instant publishedAt;

    protected OutboxEvent() {}

    public OutboxEvent(UUID eventId, String topic, String eventKey, String eventType, String payload) {
        this.eventId = eventId;
        this.topic = topic;
        this.eventKey = eventKey;
        this.eventType = eventType;
        this.payload = payload;
        this.createdAt = Instant.now();
    }

    /** Record headers stored with the event (traceparent, x-correlation-id): the relay runs on another thread and must keep the original trace. */
    public OutboxEvent withHeaders(String headersJson) {
        this.headers = headersJson;
        return this;
    }

    public void markPublished() {
        this.publishedAt = Instant.now();
    }

    // Getters
    public Long getId() { return id; }
    public UUID getEventId() { return eventId; }
    public String getTopic() { return topic; }
    public String getEventKey() { return eventKey; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public String getHeaders() { return headers; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getPublishedAt() { return publishedAt; }
    public boolean isPublished() { return publishedAt != null; }
}
