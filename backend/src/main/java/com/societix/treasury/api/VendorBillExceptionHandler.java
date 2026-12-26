package com.societix.treasury.api;

import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.VendorBillException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Vendor-bill failures as catalogue codes with the {@code VENDOR-BILL} suffix where the code allows one. */
@Order(0)
@RestControllerAdvice(assignableTypes = VendorBillController.class)
public class VendorBillExceptionHandler {

    @ExceptionHandler(VendorBillException.class)
    ResponseEntity<ProblemResponse> bill(VendorBillException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                exception.problem(), exception.suffix(), exception.title(), exception.getMessage(), request);
    }

    @ExceptionHandler(PayoutAuthorizationException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.FORBIDDEN, null, null, "A valid society user and tenant are required", request);
    }
}
