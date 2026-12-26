package com.societix.migration.imports;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Import failures as catalogue codes with the {@code IMPORT} suffix where the code allows one. */
@Order(0)
@RestControllerAdvice(assignableTypes = {ImportJobController.class, ImportVerificationController.class})
public class ImportExceptionHandler {

    @ExceptionHandler(ImportNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(ImportNotFoundException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.NOT_FOUND, "IMPORT", "Import not found", exception.getMessage(), request);
    }

    @ExceptionHandler(ImportConflictException.class)
    ResponseEntity<ProblemResponse> conflict(ImportConflictException exception, HttpServletRequest request) {
        String suffix = switch (exception.code()) {
            case CONFLICT, INVALID_TRANSITION -> "IMPORT";
            default -> null;
        };
        return ProblemResponse.entity(exception.code(), suffix, "Import conflict", exception.getMessage(), request);
    }
}
