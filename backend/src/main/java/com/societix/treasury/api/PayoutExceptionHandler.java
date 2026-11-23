package com.societix.treasury.api;

import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = PayoutController.class)
public class PayoutExceptionHandler {

    @ExceptionHandler(PayoutRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(PayoutRequestException exception, HttpServletRequest request) {
        return problem(400, "Invalid payout request", exception.getMessage(), "SOC-400-PAYOUT", request);
    }

    @ExceptionHandler(PayoutAuthorizationException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return problem(
                403,
                "Forbidden",
                "A valid society user and tenant are required",
                "SOC-403-PAYOUT-AUTH",
                request);
    }

    @ExceptionHandler(PayoutNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(PayoutNotFoundException exception, HttpServletRequest request) {
        return problem(404, "Payout not found", exception.getMessage(), "SOC-404-PAYOUT", request);
    }

    @ExceptionHandler(PayoutConflictException.class)
    ResponseEntity<ProblemResponse> conflict(PayoutConflictException exception, HttpServletRequest request) {
        return problem(409, "Payout conflict", exception.getMessage(), "SOC-409-PAYOUT", request);
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, String detail, String code, HttpServletRequest request) {
        ProblemResponse body = new ProblemResponse(
                "https://errors.societix.dev/" + code.toLowerCase(),
                title,
                status,
                detail,
                request.getRequestURI(),
                code,
                List.of());
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }
}
