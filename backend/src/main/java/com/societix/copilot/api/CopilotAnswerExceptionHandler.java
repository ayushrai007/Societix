package com.societix.copilot.api;

import com.societix.copilot.internal.CopilotAnswerService;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * A question whose access-log row could not be written within the answer deadline is
 * {@code 503 SOC-503-SERVICE-UNAVAILABLE-COPILOT-AUDIT} with {@code Retry-After}: nothing was read or
 * answered (docs/api/copilot-answers.md).
 */
@Order(0)
@RestControllerAdvice(assignableTypes = CopilotAnswerController.class)
public class CopilotAnswerExceptionHandler {

    static final String AUDIT_SUFFIX = "COPILOT-AUDIT";

    @ExceptionHandler(CopilotAnswerService.AuditUnavailableException.class)
    ResponseEntity<ProblemResponse> auditUnavailable(CopilotAnswerService.AuditUnavailableException exception,
                                                     HttpServletRequest request) {
        return ResponseEntity.status(ProblemCode.SERVICE_UNAVAILABLE.status())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(exception.retryAfter().toSeconds()))
                .contentType(ProblemResponse.MEDIA_TYPE)
                .body(ProblemResponse.of(ProblemCode.SERVICE_UNAVAILABLE, AUDIT_SUFFIX, "Copilot audit unavailable",
                        "The question could not be recorded in time, so it was not answered. Please try again.",
                        request, List.of()));
    }
}
