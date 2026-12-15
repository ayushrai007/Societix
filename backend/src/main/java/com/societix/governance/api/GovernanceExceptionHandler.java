package com.societix.governance.api;

import com.societix.governance.domain.GovernanceException;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps governance errors to problem+json. Details name the rule broken, never personal data. */
@RestControllerAdvice(assignableTypes = {
    CommitteeTermController.class, CommitteeHandoverController.class, TicketController.class
})
public class GovernanceExceptionHandler {

    @ExceptionHandler(GovernanceException.class)
    ResponseEntity<ProblemResponse> governance(GovernanceException exception, HttpServletRequest request) {
        return switch (exception.kind()) {
            case INVALID -> problem(400, "Invalid governance request", exception, "SOC-400-GOVERNANCE", request);
            case FORBIDDEN -> problem(403, "Forbidden", exception, "SOC-403-GOVERNANCE", request);
            case NOT_FOUND -> problem(404, "Not found", exception, "SOC-404-GOVERNANCE", request);
            case CONFLICT -> problem(409, "Governance conflict", exception, "SOC-409-GOVERNANCE", request);
        };
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, GovernanceException exception, String code, HttpServletRequest request) {
        ProblemResponse body = new ProblemResponse(
                "https://errors.societix.dev/" + code.toLowerCase(),
                title,
                status,
                exception.getMessage(),
                request.getRequestURI(),
                code,
                List.of());
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }
}
