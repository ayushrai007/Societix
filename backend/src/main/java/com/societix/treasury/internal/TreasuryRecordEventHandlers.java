package com.societix.treasury.internal;

import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Acknowledges contract and bank-account events that no feature consumes yet (review item PLT-08).
 *
 * <p>Without a handler the outbox retries an event and then parks it. The contract and bank-account rows
 * written in the same transaction are the lasting history, so each event is marked processed on its first
 * delivery. Payout events are deliberately not here: {@code treasury.payout.submitted} must reach the
 * payment aggregator.
 */
@Configuration(proxyBeanMethods = false)
public class TreasuryRecordEventHandlers {

    @Bean
    OutboxEventHandler contractRecordedHistory() {
        return new HistoryOnly("treasury.contract.recorded");
    }

    @Bean
    OutboxEventHandler contractTerminatedHistory() {
        return new HistoryOnly("treasury.contract.terminated");
    }

    @Bean
    OutboxEventHandler bankAccountRecordedHistory() {
        return new HistoryOnly("treasury.bank-account.recorded");
    }

    @Bean
    OutboxEventHandler bankSignatoriesChangedHistory() {
        return new HistoryOnly("treasury.bank-signatories.changed");
    }

    private record HistoryOnly(String eventType) implements OutboxEventHandler {

        @Override
        public String handlerKey() {
            return "treasury-record-history-v1";
        }

        @Override
        public void handle(OutboxMessage message) {
            // Nothing to do: the history row written with the event is the lasting record.
        }
    }
}
