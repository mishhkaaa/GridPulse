package com.gridpulse.platform.web;

import java.util.List;

/** Business-level HTTP error. Never carries stack traces or SQL to the client. */
public class ApiException extends RuntimeException {
    public record FieldViolation(String field, String message) {}

    private final ErrorCode code;
    private final List<FieldViolation> errors;

    public ApiException(ErrorCode code, String detail) {
        this(code, detail, List.of());
    }

    public ApiException(ErrorCode code, String detail, List<FieldViolation> errors) {
        super(detail);
        this.code = code;
        this.errors = errors;
    }

    public ErrorCode code() { return code; }
    public List<FieldViolation> errors() { return errors; }

    public static ApiException notFound(String what, Object id) {
        return new ApiException(ErrorCode.NOT_FOUND, what + " " + id + " not found");
    }
}
