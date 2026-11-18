package com.gridpulse.grid.exception;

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

    @ExceptionHandler(GridCapacityException.class)
    public ResponseEntity<ProblemDetail> handleGridCapacityException(GridCapacityException ex) {
        var pd = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        pd.setType(URI.create("urn:gridpulse:error:" + ex.getCode().toLowerCase().replace('_', '-')));
        pd.setTitle(ex.getMessage());
        pd.setProperty("code", ex.getCode());
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getStatus()).body(pd);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex) {
        var pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Validation failed");
        pd.setType(URI.create("urn:gridpulse:error:validation-failed"));
        pd.setTitle("Validation Failed");
        pd.setProperty("code", "VALIDATION_FAILED");
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        var errors = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> java.util.Map.of("field", fe.getField(), "message",
                        fe.getDefaultMessage() != null ? fe.getDefaultMessage() : "invalid"))
                .toList();
        pd.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(pd);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleGeneric(Exception ex) {
        var pd = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");
        pd.setType(URI.create("urn:gridpulse:error:internal"));
        pd.setTitle("Internal Server Error");
        pd.setProperty("code", "INTERNAL_ERROR");
        pd.setProperty("correlationId", UUID.randomUUID().toString());
        pd.setProperty("timestamp", Instant.now().toString());
        return ResponseEntity.internalServerError().body(pd);
    }
}
