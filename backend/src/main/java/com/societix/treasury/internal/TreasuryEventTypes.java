package com.societix.treasury.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Outbox event types written by treasury. The payout events other than {@code submitted} are records
 * only until SOC-111 adds consumers. {@code submitted} is the hand-off to the payment aggregator, so it
 * must never be acknowledged without a handler: it retries, is parked, and SOC-111 replays it.
 */
@Component
class TreasuryEventTypes implements EventTypeDeclarations {

    static final String PAYOUT_REQUESTED = "treasury.payout.requested";
    static final String PAYOUT_APPROVED = "treasury.payout.approved";
    static final String PAYOUT_SUBMITTED = "treasury.payout.submitted";
    static final String PAYOUT_EXECUTED = "treasury.payout.executed";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(
                EventTypeDeclaration.auditOnly(PAYOUT_REQUESTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_APPROVED, 1, "treasury"),
                EventTypeDeclaration.awaitingConsumer(PAYOUT_SUBMITTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_EXECUTED, 1, "treasury"));
    }
}
