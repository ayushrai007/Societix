package com.societix.treasury.api;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Accounting-period failures as catalogue codes with the {@code ACCOUNTING-PERIOD} suffix (SOC-50). */
@Order(0)
@RestControllerAdvice(
        assignableTypes = {
            AccountingPeriodController.class,
            AccountingPeriodCloseController.class,
            AccountingPeriodRequestController.class,
            LedgerAdjustmentController.class,
            LedgerVoucherController.class
        })
public class AccountingPeriodExceptionHandler {

    private static final String SUFFIX = "ACCOUNTING-PERIOD";

    @ExceptionHandler(AccountingPeriodRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(
            AccountingPeriodRequestException exception, HttpServletRequest request) {
        return badRequest(exception.getMessage(), request);
    }

    /** The framework's own messages can quote the input, so the detail stays generic. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemResponse> unreadable(HttpServletRequest request) {
        return badRequest("The request body is missing, malformed, or has an unsupported value", request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemResponse> wrongType(
            MethodArgumentTypeMismatchException exception, HttpServletRequest request) {
        return badRequest("The value of " + exception.getName() + " is not valid", request);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ProblemResponse> missingHeader(
            MissingRequestHeaderException exception, HttpServletRequest request) {
        return badRequest("The " + exception.getHeaderName() + " header is required", request);
    }

    @ExceptionHandler(AccountingPeriodNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(
            AccountingPeriodNotFoundException exception, HttpServletRequest request) {
        return ProblemResponse.entity(ProblemCode.NOT_FOUND, SUFFIX, "Not found", exception.getMessage(), request);
    }

    @ExceptionHandler(AccountingPeriodConflictException.class)
    ResponseEntity<ProblemResponse> conflict(
            AccountingPeriodConflictException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.CONFLICT, SUFFIX, "Accounting period conflict", exception.getMessage(), request);
    }

    private ResponseEntity<ProblemResponse> badRequest(String detail, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION, SUFFIX, "Invalid accounting period request", detail, request);
    }
}
