package com.gridpulse.session.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(SessionException.class)
    public ResponseEntity<ProblemDetail> handleSession(SessionException ex) {
        var pd = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        pd.setType(URI.create("urn:gridpulse:error:" + ex.getCode().toLowerCase().replace('_', '-')));
        pd.setProperty("code", ex.getCode());
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getStatus()).body(pd);
    }

    @ExceptionHandler(InvalidStateTransitionException.class)
    public ResponseEntity<ProblemDetail> handleInvalidTransition(InvalidStateTransitionException ex) {
        var pd = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        pd.setType(URI.create("urn:gridpulse:error:invalid-state-transition"));
        pd.setProperty("code", "INVALID_STATE_TRANSITION");
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(pd);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex) {
        var pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Validation failed");
        pd.setType(URI.create("urn:gridpulse:error:validation-failed"));
        pd.setProperty("code", "VALIDATION_FAILED");
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.badRequest().body(pd);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleGeneric(Exception ex) {
        var pd = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");
        pd.setType(URI.create("urn:gridpulse:error:internal"));
        pd.setProperty("code", "INTERNAL_ERROR");
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.internalServerError().body(pd);
    }
}
