package com.societix.platform.reports.internal;

import com.societix.platform.outbox.OutboxEventHandler;
import com.societix.platform.outbox.OutboxMessage;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Prepares the file of a requested report run. The request event is written in the same transaction
 * as the run, so a run is never left without a worker; the outbox retries a failed attempt.
 */
@Component
class ReportRunWorker implements OutboxEventHandler {

    private final ReportRuns runs;

    ReportRunWorker(ReportRuns runs) {
        this.runs = runs;
    }

    @Override
    public String eventType() {
        return ReportRunEventTypes.REQUESTED;
    }

    @Override
    public String handlerKey() {
        return ReportRunEventTypes.WORKER_KEY;
    }

    @Override
    public void handle(OutboxMessage message) {
        runs.execute(message.societyId(), UUID.fromString(message.payload().get("runId").asString()));
    }
}
