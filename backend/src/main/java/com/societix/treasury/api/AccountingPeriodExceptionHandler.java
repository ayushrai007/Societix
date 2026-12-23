package com.societix.treasury.api;

import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(
        assignableTypes = {
            AccountingPeriodController.class,
            AccountingPeriodCloseController.class,
            AccountingPeriodRequestController.class,
            LedgerAdjustmentController.class
        })
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AccountingPeriodExceptionHandler {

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
        return problem(404, "Not found", exception.getMessage(), "SOC-404-ACCOUNTING-PERIOD", request);
    }

    @ExceptionHandler(AccountingPeriodConflictException.class)
    ResponseEntity<ProblemResponse> conflict(
            AccountingPeriodConflictException exception, HttpServletRequest request) {
        return problem(
                409, "Accounting period conflict", exception.getMessage(), "SOC-409-ACCOUNTING-PERIOD", request);
    }

    private ResponseEntity<ProblemResponse> badRequest(String detail, HttpServletRequest request) {
        return problem(400, "Invalid accounting period request", detail, "SOC-400-ACCOUNTING-PERIOD", request);
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, String detail, String code, HttpServletRequest request) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new ProblemResponse(
                        "https://errors.societix.dev/" + code.toLowerCase(Locale.ROOT),
                        title,
                        status,
                        detail,
                        request.getRequestURI(),
                        code,
                        List.of()));
    }
}
