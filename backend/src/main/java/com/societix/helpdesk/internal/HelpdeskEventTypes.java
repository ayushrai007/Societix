package com.societix.helpdesk.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** Outbox event types written by the helpdesk module (SOC-24). */
@Component
class HelpdeskEventTypes implements EventTypeDeclarations {

    /** Acknowledged by {@link HelpdeskEventHandlers}; no feature consumes these yet. */
    static final String HISTORY_CONSUMER = "helpdesk-ticket-history-v1";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return Stream.of("helpdesk.ticket.raised", "helpdesk.ticket.assigned", "helpdesk.ticket.status-changed",
                        "helpdesk.ticket.commented", "helpdesk.ticket.reopened")
                .map(type -> EventTypeDeclaration.consumed(type, 1, "helpdesk", HISTORY_CONSUMER))
                .toList();
    }
}
