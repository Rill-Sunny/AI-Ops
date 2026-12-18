package com.agentops.aiopsagent.api;

import jakarta.validation.ConstraintViolationException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.util.Map;

@Profile("api")
@RestControllerAdvice
public class ApiErrorHandler {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> domain(ApiException error) {
        return ResponseEntity.status(error.status()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(Map.of("code", error.code(), "message", error.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> fields(MethodArgumentNotValidException error) {
        var fields = error.getBindingResult().getFieldErrors().stream()
                .map(field -> field.getField() + ": " + field.getDefaultMessage()).distinct().sorted().toList();
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_INPUT",
                "message", "Required fields are missing or out of range", "fields", fields));
    }

    @ExceptionHandler({ConstraintViolationException.class,
            HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    ResponseEntity<?> invalid(Exception error) {
        return domain(ApiException.invalid("Required fields are missing, malformed or out of range"));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<?> duplicate() {
        return domain(new ApiException(409, "VERSION_EXISTS", "The identifier/version is immutable; register a new version"));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<?> database() {
        return domain(new ApiException(503, "DATABASE_UNAVAILABLE", "Database operation failed; retry with the same idempotency key"));
    }
}
