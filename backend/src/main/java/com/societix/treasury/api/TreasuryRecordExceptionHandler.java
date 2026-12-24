package com.societix.treasury.api;

import com.societix.platform.error.ProblemResponse;
import com.societix.platform.error.TraceId;
import com.societix.treasury.domain.TreasuryRecordException;
import com.societix.treasury.domain.TreasuryRecordNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps vendor contract and bank account errors to problem+json. */
@Order(0)
@RestControllerAdvice(assignableTypes = {VendorContractController.class, BankAccountController.class})
public class TreasuryRecordExceptionHandler {

    @ExceptionHandler(TreasuryRecordException.class)
    ResponseEntity<ProblemResponse> invalid(TreasuryRecordException exception, HttpServletRequest request) {
        if (exception.isStale()) {
            return problem(409, "Stale version", exception.getMessage(), "SOC-409-STALE-VERSION", request);
        }
        return exception.isConflict()
                ? problem(409, "Treasury record conflict", exception.getMessage(), "SOC-409-TREASURY-RECORD", request)
                : problem(400, "Invalid treasury record", exception.getMessage(), "SOC-400-TREASURY-RECORD", request);
    }

    @ExceptionHandler(TreasuryRecordNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(TreasuryRecordNotFoundException exception, HttpServletRequest request) {
        return problem(404, "Treasury record not found", exception.getMessage(), "SOC-404-TREASURY-RECORD", request);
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
                TraceId.of(request),
                List.of());
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }
}
