package com.societix.migration.imports;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Parallel-run failures as catalogue codes with the {@code PARALLEL-RUN} suffix where the code allows one. */
@Order(0)
@RestControllerAdvice(assignableTypes = ParallelRunController.class)
public class ParallelRunExceptionHandler {

    @ExceptionHandler(ParallelRunNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(ParallelRunNotFoundException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.NOT_FOUND, "PARALLEL-RUN", "Parallel run not found", exception.getMessage(), request);
    }

    @ExceptionHandler(ImportConflictException.class)
    ResponseEntity<ProblemResponse> conflict(ImportConflictException exception, HttpServletRequest request) {
        String suffix = switch (exception.code()) {
            case CONFLICT, INVALID_TRANSITION -> "PARALLEL-RUN";
            default -> null;
        };
        return ProblemResponse.entity(
                exception.code(), suffix, "Parallel run conflict", exception.getMessage(), request);
    }
}
