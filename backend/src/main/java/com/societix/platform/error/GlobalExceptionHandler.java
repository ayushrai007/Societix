package com.societix.platform.error;

import com.societix.platform.BadRequestException;
import com.societix.platform.web.StaleVersionException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.Comparator;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemResponse> validation(MethodArgumentNotValidException exception, HttpServletRequest request) {
        List<ProblemResponse.FieldError> errors = exception.getBindingResult().getFieldErrors().stream()
                .sorted(Comparator.comparing(org.springframework.validation.FieldError::getField))
                .map(error -> new ProblemResponse.FieldError(error.getField(), error.getDefaultMessage()))
                .toList();
        return problem(
                400,
                "Validation failed",
                "Request validation failed",
                "SOC-400-VALIDATION",
                request,
                errors);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemResponse> unreadableBody(HttpServletRequest request) {
        return problem(400, "Validation failed", "The request body is not valid for this endpoint",
                "SOC-400-VALIDATION", request, List.of());
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ProblemResponse> methodValidation(
            ConstraintViolationException exception, HttpServletRequest request) {
        List<ProblemResponse.FieldError> errors = exception.getConstraintViolations().stream()
                .map(violation -> new ProblemResponse.FieldError(
                        violation.getPropertyPath().toString(), violation.getMessage()))
                .sorted(Comparator.comparing(ProblemResponse.FieldError::field))
                .toList();
        return problem(
                400,
                "Validation failed",
                "Request validation failed",
                "SOC-400-VALIDATION",
                request,
                errors);
    }

    @ExceptionHandler(UnauthenticatedException.class)
    ResponseEntity<ProblemResponse> unauthenticated(HttpServletRequest request) {
        return problem(401, "Unauthenticated", "Admin authentication is required", "SOC-401-UNAUTHENTICATED", request, List.of());
    }

    @ExceptionHandler(ForbiddenException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return problem(403, "Forbidden", "Platform admin permission is required", "SOC-403-FORBIDDEN", request, List.of());
    }

    @ExceptionHandler(BadRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(BadRequestException exception, HttpServletRequest request) {
        return problem(
                400,
                exception.title(),
                exception.getMessage(),
                exception.code(),
                request,
                List.of());
    }

    @ExceptionHandler(StaleVersionException.class)
    ResponseEntity<ProblemResponse> staleVersion(StaleVersionException exception, HttpServletRequest request) {
        return problem(409, "Stale version", exception.getMessage(), "SOC-409-STALE-VERSION", request, List.of());
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ProblemResponse> responseStatus(ResponseStatusException exception, HttpServletRequest request) {
        int status = exception.getStatusCode().value();
        String code = responseStatusCode(status);
        HttpStatus httpStatus = HttpStatus.resolve(status);
        String title = httpStatus == null ? "Request failed" : httpStatus.getReasonPhrase();
        String detail = exception.getReason() == null ? title : exception.getReason();
        return problem(status, title, detail, code, request, List.of());
    }

    private ResponseEntity<ProblemResponse> problem(
            int status,
            String title,
            String detail,
            String code,
            HttpServletRequest request,
            List<ProblemResponse.FieldError> errors) {
        ProblemResponse body = new ProblemResponse(
                errorType(code),
                title,
                status,
                detail,
                request.getRequestURI(),
                code,
                errors);
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }

    private String errorType(String code) {
        return switch (code) {
            case "SOC-400-VALIDATION" -> "https://errors.societix.dev/validation";
            case "SOC-400-REQUEST" -> "https://errors.societix.dev/request";
            case "SOC-401-UNAUTHENTICATED" -> "https://errors.societix.dev/unauthenticated";
            case "SOC-403-FORBIDDEN" -> "https://errors.societix.dev/forbidden";
            case "SOC-404-NOT-FOUND" -> "https://errors.societix.dev/not-found";
            case "SOC-409-STALE-VERSION" -> "https://errors.societix.dev/stale-version";
            case "SOC-409-CONFLICT" -> "https://errors.societix.dev/conflict";
            case "SOC-400-FINANCIAL-STATEMENT" -> "https://errors.societix.dev/financial-statement-request";
            default -> "https://errors.societix.dev/internal";
        };
    }

    private String responseStatusCode(int status) {
        return switch (status) {
            case 400 -> "SOC-400-REQUEST";
            case 403 -> "SOC-403-FORBIDDEN";
            case 404 -> "SOC-404-NOT-FOUND";
            case 409 -> "SOC-409-CONFLICT";
            default -> "SOC-" + status + "-REQUEST";
        };
    }
}
