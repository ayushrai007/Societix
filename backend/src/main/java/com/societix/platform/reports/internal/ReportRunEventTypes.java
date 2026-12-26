package com.societix.platform.reports.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

/** The outbox event type written when a report run is requested (SOC-25). */
@Component
class ReportRunEventTypes implements EventTypeDeclarations {

    static final String REQUESTED = "platform.report-run.requested";
    static final String WORKER_KEY = "platform-report-run-worker-v1";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(EventTypeDeclaration.consumed(REQUESTED, 1, "platform.reports", WORKER_KEY));
    }
}
