package com.gridpulse.grid.exception;

import org.springframework.http.HttpStatus;

public class GridCapacityException extends RuntimeException {

    private final String code;
    private final HttpStatus status;

    public GridCapacityException(String code, String message, HttpStatus status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public String getCode() { return code; }
    public HttpStatus getStatus() { return status; }

    public static GridCapacityException insufficientCapacity(String detail) {
        return new GridCapacityException("INSUFFICIENT_CAPACITY", detail, HttpStatus.CONFLICT);
    }

    public static GridCapacityException reservationExpired(String detail) {
        return new GridCapacityException("RESERVATION_EXPIRED", detail, HttpStatus.CONFLICT);
    }

    public static GridCapacityException reservationReleased(String detail) {
        return new GridCapacityException("RESERVATION_RELEASED", detail, HttpStatus.CONFLICT);
    }

    public static GridCapacityException notFound(String detail) {
        return new GridCapacityException("NOT_FOUND", detail, HttpStatus.NOT_FOUND);
    }

    public static GridCapacityException conflict(String detail) {
        return new GridCapacityException("CONFLICT", detail, HttpStatus.CONFLICT);
    }

    public static GridCapacityException idempotencyKeyReused(String detail) {
        return new GridCapacityException("IDEMPOTENCY_KEY_REUSED", detail, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    public static GridCapacityException invalidStateTransition(String detail) {
        return new GridCapacityException("INVALID_STATE_TRANSITION", detail, HttpStatus.CONFLICT);
    }
}
