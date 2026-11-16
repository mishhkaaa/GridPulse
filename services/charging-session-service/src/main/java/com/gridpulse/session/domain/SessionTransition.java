package com.gridpulse.session.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** Append-only audit log entry for session state transitions. */
@Entity
@Table(name = "session_transitions")
public class SessionTransition {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private UUID sessionId;

    @Column(name = "from_status")
    private String fromStatus;

    @Column(name = "to_status", nullable = false)
    private String toStatus;

    @Column(name = "trigger", nullable = false)
    private String trigger;

    @Column(name = "reason")
    private String reason;

    @Column(name = "causation_id")
    private UUID causationId;

    @Column(name = "at", nullable = false, updatable = false)
    private Instant at;

    protected SessionTransition() {}

    public SessionTransition(UUID sessionId, SessionStatus from, SessionStatus to,
                               String trigger, String reason, UUID causationId, Instant at) {
        this.sessionId = sessionId;
        this.fromStatus = from != null ? from.name() : null;
        this.toStatus = to.name();
        this.trigger = trigger;
        this.reason = reason;
        this.causationId = causationId;
        this.at = at;
    }

    public Long getId() { return id; }
    public UUID getSessionId() { return sessionId; }
    public String getFromStatus() { return fromStatus; }
    public String getToStatus() { return toStatus; }
    public String getTrigger() { return trigger; }
    public String getReason() { return reason; }
    public UUID getCausationId() { return causationId; }
    public Instant getAt() { return at; }
}
