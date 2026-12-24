package com.societix.governance.internal;

import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Acknowledges committee and handover events that no feature consumes yet (review item PLT-08).
 *
 * <p>Without a handler the outbox retries an event and then parks it. The committee and handover tables
 * written in the same transaction are the lasting history, so each event is marked processed
 * on its first delivery. A feature that starts consuming a type adds its own handler.
 */
@Configuration(proxyBeanMethods = false)
public class GovernanceEventHandlers {

    @Bean
    OutboxEventHandler committeeTermRecordedHistory() {
        return new HistoryOnly("governance.committee.term.recorded");
    }

    @Bean
    OutboxEventHandler committeeHandoverCreatedHistory() {
        return new HistoryOnly("governance.committee.handover.created");
    }

    @Bean
    OutboxEventHandler committeeHandoverPackGeneratedHistory() {
        return new HistoryOnly("governance.committee.handover.pack-generated");
    }

    @Bean
    OutboxEventHandler committeeHandoverTransferredHistory() {
        return new HistoryOnly("governance.committee.handover.transferred");
    }

    @Bean
    OutboxEventHandler committeeHandoverAcknowledgedHistory() {
        return new HistoryOnly("governance.committee.handover.acknowledged");
    }

    @Bean
    OutboxEventHandler committeeHandoverCancelledHistory() {
        return new HistoryOnly("governance.committee.handover.cancelled");
    }

    private record HistoryOnly(String eventType) implements OutboxEventHandler {

        @Override
        public String handlerKey() {
            return "governance-committee-history-v1";
        }

        @Override
        public void handle(OutboxMessage message) {
            // Nothing to do: the history row written with the event is the lasting record.
        }
    }
}
