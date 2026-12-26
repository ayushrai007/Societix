package com.societix.governance.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** Outbox event types written by the governance module (SOC-24, SOC-165, SOC-167, SOC-163). */
@Component
class GovernanceEventTypes implements EventTypeDeclarations {

    /** Acknowledged by {@link GovernanceEventHandlers}; no feature consumes these yet. */
    static final String HISTORY_CONSUMER = "governance-committee-history-v1";
    /** SOC-167: records only; the poll row is the record, and responses write no event. */
    static final String POLL_CREATED = "governance.poll.created";
    static final String POLL_CLOSED = "governance.poll.closed";
    /** SOC-163: records only; a capex resolution put, and its outcome once tallied. No ballot or voter. */
    static final String SPENDING_PROPOSED = "governance.resolution.spending-proposed";
    static final String SPENDING_DECIDED = "governance.resolution.spending-decided";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        // SOC-165 documents feed the knowledge index (SOC-180), whose consumer is not built yet. Until it
        // is, these events retry and are then parked, so SOC-180 can replay them instead of losing them.
        List<EventTypeDeclaration> documents = List.of(
                EventTypeDeclaration.awaitingConsumer(DocumentService.PUBLISHED, 1, "governance"),
                EventTypeDeclaration.awaitingConsumer(DocumentService.SUPERSEDED, 1, "governance"));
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
        types.add(EventTypeDeclaration.auditOnly(SPENDING_PROPOSED, 1, "governance"));
        types.add(EventTypeDeclaration.auditOnly(SPENDING_DECIDED, 1, "governance"));
        types.addAll(documents);
        return types;
    }
}
