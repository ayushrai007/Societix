package com.societix.treasury.api;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Payout failures as catalogue codes with the {@code PAYOUT} suffix where the code allows one. */
@Order(0)
@RestControllerAdvice(assignableTypes = PayoutController.class)
public class PayoutExceptionHandler {

    @ExceptionHandler(PayoutRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(PayoutRequestException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION, "PAYOUT", "Invalid payout request", exception.getMessage(), request);
    }

    @ExceptionHandler(PayoutAuthorizationException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.FORBIDDEN, null, null, "A valid society user and tenant are required", request);
    }

    @ExceptionHandler(PayoutNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(PayoutNotFoundException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.NOT_FOUND, "PAYOUT", "Payout not found", exception.getMessage(), request);
    }

    @ExceptionHandler(PayoutConflictException.class)
    ResponseEntity<ProblemResponse> conflict(PayoutConflictException exception, HttpServletRequest request) {
        return switch (exception.kind()) {
            case MAKER_CHECKER -> ProblemResponse.entity(
                    ProblemCode.MAKER_CHECKER, null, "Payout conflict", exception.getMessage(), request);
            case IDEMPOTENCY_CONFLICT -> ProblemResponse.entity(
                    ProblemCode.IDEMPOTENCY_CONFLICT, null, "Payout conflict", exception.getMessage(), request);
            case STALE_VERSION -> ProblemResponse.entity(
                    ProblemCode.STALE_VERSION, null, "Payout conflict", exception.getMessage(), request);
            case INVALID_TRANSITION -> ProblemResponse.entity(
                    ProblemCode.INVALID_TRANSITION, "PAYOUT", "Payout conflict", exception.getMessage(), request);
        };
    }
}
