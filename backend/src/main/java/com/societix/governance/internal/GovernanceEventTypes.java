package com.societix.governance.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** Outbox event types written by the governance module (SOC-24). */
@Component
class GovernanceEventTypes implements EventTypeDeclarations {

    /** Acknowledged by {@link GovernanceEventHandlers}; no feature consumes these yet. */
    static final String HISTORY_CONSUMER = "governance-committee-history-v1";
    /** SOC-167: records only; the poll row is the record, and responses write no event. */
    static final String POLL_CREATED = "governance.poll.created";
    static final String POLL_CLOSED = "governance.poll.closed";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        List<EventTypeDeclaration> types = Stream.of(
                        "governance.committee.term.recorded",
                        "governance.committee.handover.created",
                        "governance.committee.handover.pack-generated",
                        "governance.committee.handover.transferred",
                        "governance.committee.handover.acknowledged",
                        "governance.committee.handover.cancelled")
                .map(type -> EventTypeDeclaration.consumed(type, 1, "governance", HISTORY_CONSUMER))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        types.add(EventTypeDeclaration.auditOnly(POLL_CREATED, 1, "governance"));
        types.add(EventTypeDeclaration.auditOnly(POLL_CLOSED, 1, "governance"));
        return types;
    }
}
