package com.societix.treasury.internal;

import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Acknowledges accounting-period events that no feature consumes yet.
 *
 * <p>The outbox retries and then parks an event type without a handler. These events need no action
 * today: the {@code accounting_period_event} row written in the same transaction is the lasting
 * history. So each one is marked processed on its first delivery.
 *
 * <p>Every new period event type needs a bean here or a handler of its own. A feature that starts
 * consuming a type adds its own handler, which receives new events only; it reads earlier ones from
 * {@code accounting_period_event}. Never acknowledge an event this way if something must act on it,
 * such as {@code treasury.payout.submitted}.
 */
@Configuration(proxyBeanMethods = false)
public class AccountingPeriodEventHandlers {

    @Bean
    OutboxEventHandler periodCreatedHistory() {
        return new HistoryOnly("treasury.period.created");
    }

    @Bean
    OutboxEventHandler periodRequestRaisedHistory() {
        return new HistoryOnly("treasury.period.request-raised");
    }

    @Bean
    OutboxEventHandler periodRequestDecidedHistory() {
        return new HistoryOnly("treasury.period.request-decided");
    }

    @Bean
    OutboxEventHandler periodModeChangedHistory() {
        return new HistoryOnly("treasury.period.mode-changed");
    }

    @Bean
    OutboxEventHandler periodCoverageLowHistory() {
        return new HistoryOnly("treasury.period.coverage-low");
    }

    @Bean
    OutboxEventHandler periodClosingStartedHistory() {
        return new HistoryOnly("treasury.period.closing-started");
    }

    @Bean
    OutboxEventHandler periodClosedHistory() {
        return new HistoryOnly("treasury.period.closed");
    }

    @Bean
    OutboxEventHandler periodCloseRejectedHistory() {
        return new HistoryOnly("treasury.period.close-rejected");
    }

    @Bean
    OutboxEventHandler periodReopenedHistory() {
        return new HistoryOnly("treasury.period.reopened");
    }

    @Bean
    OutboxEventHandler financialYearClosedHistory() {
        return new HistoryOnly("treasury.financial-year.closed");
    }

    private record HistoryOnly(String eventType) implements OutboxEventHandler {

        @Override
        public String handlerKey() {
            return "treasury-period-history-v1";
        }

        @Override
        public void handle(OutboxMessage message) {
            // Nothing to do: the history row already exists.
        }
    }
}
