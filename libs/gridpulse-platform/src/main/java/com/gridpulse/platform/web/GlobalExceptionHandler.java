package com.gridpulse.platform.web;

import com.gridpulse.platform.messaging.EventCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** RFC 9457 problem+json for every error (docs/contracts/error-handling.md). PROVISIONAL - owner: Person 1 (P1-03). */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> api(ApiException e, HttpServletRequest req) {
        return build(e.code(), e.getMessage(), req, e.errors());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> invalid(MethodArgumentNotValidException e, HttpServletRequest req) {
        List<ApiException.FieldViolation> v = e.getBindingResult().getFieldErrors().stream()
                .map(f -> new ApiException.FieldViolation(f.getField(), String.valueOf(f.getDefaultMessage()))).toList();
        List<ApiException.FieldViolation> g = e.getBindingResult().getGlobalErrors().stream()
                .map(f -> new ApiException.FieldViolation(f.getObjectName(), String.valueOf(f.getDefaultMessage()))).toList();
        return build(ErrorCode.VALIDATION_FAILED, "request validation failed", req, java.util.stream.Stream.concat(v.stream(), g.stream()).toList());
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ProblemDetail> methodValidation(HandlerMethodValidationException e, HttpServletRequest req) {
        List<ApiException.FieldViolation> v = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream().map(err -> new ApiException.FieldViolation(
                        r.getMethodParameter().getParameterName(), String.valueOf(err.getDefaultMessage())))).toList();
        return build(ErrorCode.VALIDATION_FAILED, "request validation failed", req, v);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingRequestHeaderException.class})
    public ResponseEntity<ProblemDetail> malformed(Exception e, HttpServletRequest req) {
        String detail = e instanceof MissingRequestHeaderException m ? "missing header " + m.getHeaderName()
                : e instanceof MissingServletRequestParameterException p ? "missing parameter " + p.getParameterName()
                : e instanceof MethodArgumentTypeMismatchException t ? "invalid value for '" + t.getName() + "'"
                : "request body is missing or not valid JSON for this endpoint";
        return build(ErrorCode.MALFORMED_REQUEST, detail, req, List.of());
    }

    @ExceptionHandler({NoResourceFoundException.class})
    public ResponseEntity<ProblemDetail> noResource(Exception e, HttpServletRequest req) {
        return build(ErrorCode.NOT_FOUND, "no such endpoint", req, List.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> methodNotAllowed(HttpRequestMethodNotSupportedException e, HttpServletRequest req) {
        ProblemDetail pd = base(ErrorCode.MALFORMED_REQUEST, "method " + e.getMethod() + " not supported", req, List.of());
        pd.setStatus(405);
        return ResponseEntity.status(405).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<ProblemDetail> duplicate(DuplicateKeyException e, HttpServletRequest req) {
        log.info("unique constraint violation: {}", e.getMostSpecificCause().getMessage());
        return build(ErrorCode.CONFLICT, "resource already exists or violates a uniqueness rule", req, List.of());
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ProblemDetail> dataAccess(DataAccessException e, HttpServletRequest req) {
        log.error("data access failure", e);
        return build(ErrorCode.DEPENDENCY_UNAVAILABLE, "the data store is temporarily unavailable", req, List.of());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> fallback(Exception e, HttpServletRequest req) {
        log.error("unhandled exception on {} {}", req.getMethod(), req.getRequestURI(), e);
        return build(ErrorCode.INTERNAL_ERROR, "an unexpected error occurred", req, List.of());
    }

    private ResponseEntity<ProblemDetail> build(ErrorCode code, String detail, HttpServletRequest req, List<ApiException.FieldViolation> errors) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(code.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (code == ErrorCode.DEPENDENCY_UNAVAILABLE) b.header("Retry-After", "5");
        return b.body(base(code, detail, req, errors));
    }

    private ProblemDetail base(ErrorCode code, String detail, HttpServletRequest req, List<ApiException.FieldViolation> errors) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(code.status(), detail);
        pd.setType(URI.create(code.type()));
        pd.setTitle(code.title());
        pd.setInstance(URI.create(req.getRequestURI()));
        pd.setProperty("code", code.name());
        pd.setProperty("correlationId", MDC.get(EventCodec.MDC_CORRELATION_ID));
        pd.setProperty("timestamp", Instant.now().toString());
        pd.setProperty("errors", errors);
        return pd;
    }
}
