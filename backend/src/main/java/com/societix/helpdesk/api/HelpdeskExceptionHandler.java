package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.HelpdeskException;
import com.societix.platform.error.ProblemResponse;
import com.societix.platform.error.TraceId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps helpdesk errors to problem+json. Details name the rule broken, never ticket text. */
@Order(0)
@RestControllerAdvice(assignableTypes = {TicketController.class, TicketCategoryController.class})
public class HelpdeskExceptionHandler {

    @ExceptionHandler(HelpdeskException.class)
    ResponseEntity<ProblemResponse> helpdesk(HelpdeskException exception, HttpServletRequest request) {
        return switch (exception.kind()) {
            case INVALID -> problem(400, "Invalid ticket request", exception, "SOC-400-HELPDESK", request);
            case FORBIDDEN -> problem(403, "Forbidden", exception, "SOC-403-HELPDESK", request);
            case NOT_FOUND -> problem(404, "Not found", exception, "SOC-404-HELPDESK", request);
            case CONFLICT -> problem(409, "Ticket conflict", exception, "SOC-409-HELPDESK", request);
        };
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, HelpdeskException exception, String code, HttpServletRequest request) {
        ProblemResponse body = new ProblemResponse(
                "https://errors.societix.dev/" + code.toLowerCase(),
                title,
                status,
                exception.getMessage(),
                request.getRequestURI(),
                code,
                TraceId.of(request),
                List.of());
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }
}
