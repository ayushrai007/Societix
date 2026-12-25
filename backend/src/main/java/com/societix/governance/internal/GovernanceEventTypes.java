package com.societix.governance.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** Outbox event types written by the governance module (SOC-24, SOC-165). */
@Component
class GovernanceEventTypes implements EventTypeDeclarations {

    /** Acknowledged by {@link GovernanceEventHandlers}; no feature consumes these yet. */
    static final String HISTORY_CONSUMER = "governance-committee-history-v1";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        // SOC-165 documents feed the knowledge index (SOC-180), whose consumer is not built yet. Until it
        // is, these events retry and are then parked, so SOC-180 can replay them instead of losing them.
        List<EventTypeDeclaration> documents = List.of(
                EventTypeDeclaration.awaitingConsumer(DocumentService.PUBLISHED, 1, "governance"),
                EventTypeDeclaration.awaitingConsumer(DocumentService.SUPERSEDED, 1, "governance"));
        return Stream.concat(Stream.of(
                        "governance.committee.term.recorded",
                        "governance.committee.handover.created",
                        "governance.committee.handover.pack-generated",
                        "governance.committee.handover.transferred",
                        "governance.committee.handover.acknowledged",
                        "governance.committee.handover.cancelled")
                .map(type -> EventTypeDeclaration.consumed(type, 1, "governance", HISTORY_CONSUMER)),
                        documents.stream())
                .toList();
    }
}
