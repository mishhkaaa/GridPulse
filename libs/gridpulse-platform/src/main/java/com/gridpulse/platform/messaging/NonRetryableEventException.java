package com.gridpulse.platform.messaging;

/** Thrown by consumers for events that can never succeed (unparseable, unsupported version, contract violation): straight to the DLQ, no retries. */
public class NonRetryableEventException extends RuntimeException {
    public NonRetryableEventException(String message) { super(message); }
    public NonRetryableEventException(String message, Throwable cause) { super(message, cause); }
}
