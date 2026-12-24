package com.societix.treasury.api;

import com.societix.platform.error.ProblemResponse;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.VendorException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = VendorController.class)
public class VendorExceptionHandler {

    @ExceptionHandler(VendorException.class)
    ResponseEntity<ProblemResponse> vendor(VendorException exception, HttpServletRequest request) {
        return problem(exception.status(), exception.title(), exception.getMessage(), exception.code(), request);
    }

    @ExceptionHandler(PayoutAuthorizationException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return problem(403, "Forbidden", "A valid society user and tenant are required", "SOC-403-FORBIDDEN", request);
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
