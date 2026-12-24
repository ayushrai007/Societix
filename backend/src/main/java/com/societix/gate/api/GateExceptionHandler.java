package com.societix.gate.api;

import com.societix.gate.internal.GateDecisionException;
import com.societix.platform.error.ProblemResponse;
import com.societix.platform.error.TraceId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import org.springframework.http.MediaType;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Order(0)
@RestControllerAdvice(assignableTypes = GateController.class)
class GateExceptionHandler {

    @ExceptionHandler(GateDecisionException.class)
    ResponseEntity<ProblemResponse> decisionError(GateDecisionException exception, HttpServletRequest request) {
        return switch (exception.reason()) {
            case NOT_FOUND -> problem(404, "Visit not found", "No visit is available to this resident.",
                    "SOC-404-GATE-VISIT", request);
            case ALREADY_DECIDED -> problem(409, "Visit already decided", "The previous decision remains in effect.",
                    "SOC-409-GATE-DECISION", request);
        };
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, String detail, String code, HttpServletRequest request) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new ProblemResponse("https://errors.societix.dev/" + code.toLowerCase(Locale.ROOT),
                        title, status, detail, request.getRequestURI(), code, TraceId.of(request), List.of()));
    }
}
