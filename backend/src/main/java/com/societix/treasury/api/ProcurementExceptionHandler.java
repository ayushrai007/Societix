package com.societix.treasury.api;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.ProcurementException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Procurement failures as catalogue codes with the {@code PURCHASE-REQUEST}, {@code QUOTATION},
 * {@code PURCHASE-ORDER} or {@code GOODS-RECEIPT} suffix.
 */
@Order(0)
@RestControllerAdvice(assignableTypes = {PurchaseRequestController.class, PurchaseOrderController.class})
public class ProcurementExceptionHandler {

    @ExceptionHandler(ProcurementException.class)
    ResponseEntity<ProblemResponse> procurement(ProcurementException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                exception.problem(), exception.suffix(), exception.title(), exception.getMessage(), request);
    }

    @ExceptionHandler(PayoutAuthorizationException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.FORBIDDEN, null, null, "A valid society user and tenant are required", request);
    }
}
