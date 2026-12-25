package com.societix.helpdesk.internal;

import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Acknowledges ticket events that no feature consumes yet (review item PLT-08).
 *
 * <p>Without a handler the outbox retries an event and then parks it. {@code ticket_event}, written in the
 * same transaction, is the lasting history, so each event is marked processed on its first delivery. A
 * feature that starts consuming a type adds its own handler, which receives new events only.
 */
@Configuration(proxyBeanMethods = false)
public class HelpdeskEventHandlers {

    @Bean
    OutboxEventHandler ticketRaisedHistory() {
        return new HistoryOnly("helpdesk.ticket.raised");
    }

    @Bean
    OutboxEventHandler ticketAssignedHistory() {
        return new HistoryOnly("helpdesk.ticket.assigned");
    }

    @Bean
    OutboxEventHandler ticketStatusChangedHistory() {
        return new HistoryOnly("helpdesk.ticket.status-changed");
    }

    @Bean
    OutboxEventHandler ticketCommentedHistory() {
        return new HistoryOnly("helpdesk.ticket.commented");
    }

    @Bean
    OutboxEventHandler ticketReopenedHistory() {
        return new HistoryOnly("helpdesk.ticket.reopened");
    }

    private record HistoryOnly(String eventType) implements OutboxEventHandler {

        @Override
        public String handlerKey() {
            return "helpdesk-ticket-history-v1";
        }

        @Override
        public void handle(OutboxMessage message) {
            // Nothing to do: the history row written with the event is the lasting record.
        }
    }
}
