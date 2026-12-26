package com.societix.copilot.api;

import com.societix.copilot.internal.CopilotConversationException;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Conversation and ticket-draft errors as catalogue codes: {@code SOC-404-NOT-FOUND-COPILOT-CONVERSATION},
 * {@code SOC-404-NOT-FOUND-COPILOT-TICKET-DRAFT}, {@code SOC-409-INVALID-TRANSITION-COPILOT-TICKET-DRAFT},
 * {@code SOC-503-SERVICE-UNAVAILABLE-COPILOT-CONVERSATION} and {@code SOC-403-FORBIDDEN}
 * (docs/api/copilot-conversations.md).
 */
@Order(0)
@RestControllerAdvice(assignableTypes = CopilotConversationController.class)
public class CopilotConversationExceptionHandler {

    @ExceptionHandler(CopilotConversationException.class)
    ResponseEntity<ProblemResponse> conversation(CopilotConversationException exception, HttpServletRequest request) {
        return ProblemResponse.entity(exception.code(), exception.suffix(), exception.title(), exception.getMessage(),
                request);
    }
}
