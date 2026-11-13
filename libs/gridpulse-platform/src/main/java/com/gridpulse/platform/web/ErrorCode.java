package com.gridpulse.platform.web;

import org.springframework.http.HttpStatus;

/** Stable error codes from docs/contracts/error-handling.md. Clients switch on {@code code}, never on detail text. */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Validation failed"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
    CONFLICT(HttpStatus.CONFLICT, "Conflict"),
    INVALID_STATE_TRANSITION(HttpStatus.CONFLICT, "Invalid state transition"),
    INSUFFICIENT_CAPACITY(HttpStatus.CONFLICT, "Insufficient feeder capacity"),
    RESERVATION_EXPIRED(HttpStatus.CONFLICT, "Reservation expired"),
    RESERVATION_RELEASED(HttpStatus.CONFLICT, "Reservation released"),
    CHARGER_UNAVAILABLE(HttpStatus.CONFLICT, "Charger unavailable"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency key reused with a different request"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Rate limited"),
    DEPENDENCY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Dependency unavailable"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() { return status; }
    public String title() { return title; }
    public String type() { return "urn:gridpulse:error:" + name().toLowerCase().replace('_', '-'); }
}
