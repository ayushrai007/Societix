package com.societix.treasury.internal;

import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import com.societix.treasury.data.PayoutProviderRepository;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The consumer of {@code treasury.payout.submitted} and its replay job (SOC-111). The consumer hands
 * the payout to the payment aggregator in the dispatch transaction. If no aggregator is enabled the
 * event fails, retries and is eventually parked; the daily replay job then hands off every submitted
 * payout that has no hand-off yet, so neither a parked event nor an outage loses a payout.
 */
@Configuration(proxyBeanMethods = false)
public class PayoutHandOffs {

    static final String HANDLER_KEY = "treasury-payout-provider-v1";

    @Bean
    OutboxEventHandler payoutSubmittedHandOff(PayoutLifecycleService lifecycle) {
        return new OutboxEventHandler() {
            @Override
            public String eventType() {
                return TreasuryEventTypes.PAYOUT_SUBMITTED;
            }

            @Override
            public String handlerKey() {
                return HANDLER_KEY;
            }

            @Override
            public void handle(OutboxMessage message) {
                lifecycle.handOff(message.societyId(), UUID.fromString(message.payload().get("payoutId").asText()));
            }
        };
    }

    @Bean
    DueWorkJob payoutHandOffReplay(
            PayoutLifecycleService lifecycle, PayoutProviderRepository provider, PlatformTransactionManager manager) {
        return new ReplayJob(lifecycle, provider, new TransactionTemplate(manager));
    }

    /** Hands off submitted payouts that never reached the aggregator, society by society. */
    static final class ReplayJob implements DueWorkJob {

        private static final Logger logger = LoggerFactory.getLogger(ReplayJob.class);
        private static final int PAGE_SIZE = 200;

        private final PayoutLifecycleService lifecycle;
        private final PayoutProviderRepository provider;
        private final TransactionTemplate transactions;

        ReplayJob(PayoutLifecycleService lifecycle, PayoutProviderRepository provider, TransactionTemplate transactions) {
            this.lifecycle = lifecycle;
            this.provider = provider;
            this.transactions = transactions;
        }

        @Override
        public String jobKey() {
            return "treasury.payout-hand-off-replay";
        }

        @Override
        public void runDueWork() {
            UUID after = null;
            while (true) {
                UUID cursor = after;
                List<UUID> societies = transactions.execute(status -> provider.societiesWithUnsentSubmissions(cursor, PAGE_SIZE));
                for (UUID society : societies) {
                    replay(society);
                }
                if (societies.size() < PAGE_SIZE) {
                    return;
                }
                after = societies.getLast();
            }
        }

        private void replay(UUID society) {
            List<UUID> payouts = lifecycle.unsentSubmissions(society, PAGE_SIZE);
            for (UUID payout : payouts) {
                try {
                    lifecycle.handOff(society, payout);
                } catch (RuntimeException exception) {
                    logger.atWarn()
                            .addKeyValue("jobKey", jobKey())
                            .addKeyValue("societyId", society)
                            .addKeyValue("failureType", exception.getClass().getSimpleName())
                            .log("A submitted payout could not be handed to the payment aggregator");
                }
            }
        }
    }
}
