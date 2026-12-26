package com.societix.copilot.internal;

import com.societix.platform.error.ProblemCode;

/**
 * A conversation or ticket-draft request that cannot be carried out, with the catalogue code it answers
 * (docs/api/copilot-conversations.md). The detail never holds what a member typed.
 */
public final class CopilotConversationException extends RuntimeException {

    static final String CONVERSATION = "COPILOT-CONVERSATION";
    static final String TICKET_DRAFT = "COPILOT-TICKET-DRAFT";

    private final ProblemCode code;
    private final String suffix;
    private final String title;

    private CopilotConversationException(ProblemCode code, String suffix, String title, String detail) {
        super(detail);
        this.code = code;
        this.suffix = suffix;
        this.title = title;
    }

    static CopilotConversationException conversationNotFound() {
        return new CopilotConversationException(ProblemCode.NOT_FOUND, CONVERSATION, "Conversation not found",
                "The conversation was not found");
    }

    static CopilotConversationException messageNotFound() {
        return new CopilotConversationException(ProblemCode.NOT_FOUND, CONVERSATION, "Message not found",
                "The message was not found in this conversation");
    }

    static CopilotConversationException draftNotFound() {
        return new CopilotConversationException(ProblemCode.NOT_FOUND, TICKET_DRAFT, "Ticket draft not found",
                "The ticket draft was not found");
    }

    static CopilotConversationException draftConflict(String detail) {
        return new CopilotConversationException(ProblemCode.INVALID_TRANSITION, TICKET_DRAFT, "Ticket draft conflict",
                detail);
    }

    static CopilotConversationException unavailable() {
        return new CopilotConversationException(ProblemCode.SERVICE_UNAVAILABLE, CONVERSATION,
                "Copilot conversations unavailable", "Conversations cannot be stored right now");
    }

    static CopilotConversationException noMembership() {
        return new CopilotConversationException(ProblemCode.FORBIDDEN, null, null,
                "An approved society membership is required");
    }

    public ProblemCode code() {
        return code;
    }

    public String suffix() {
        return suffix;
    }

    public String title() {
        return title;
    }
}
