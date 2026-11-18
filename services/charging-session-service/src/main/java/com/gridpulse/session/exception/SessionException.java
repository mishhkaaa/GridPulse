package com.gridpulse.session.exception;

import org.springframework.http.HttpStatus;

public class SessionException extends RuntimeException {
    private final String code;
    private final HttpStatus status;

    public SessionException(String code, String message, HttpStatus status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public String getCode() { return code; }
    public HttpStatus getStatus() { return status; }

    public static SessionException notFound(String msg) {
        return new SessionException("NOT_FOUND", msg, HttpStatus.NOT_FOUND);
    }
    public static SessionException conflict(String msg) {
        return new SessionException("CONFLICT", msg, HttpStatus.CONFLICT);
    }
    public static SessionException validationFailed(String msg) {
        return new SessionException("VALIDATION_FAILED", msg, HttpStatus.BAD_REQUEST);
    }
    public static SessionException idempotencyKeyReused(String msg) {
        return new SessionException("IDEMPOTENCY_KEY_REUSED", msg, HttpStatus.UNPROCESSABLE_ENTITY);
    }
}
