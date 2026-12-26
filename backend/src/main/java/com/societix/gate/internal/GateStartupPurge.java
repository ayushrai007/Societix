package com.societix.gate.internal;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs the gate purge before the web server starts (SOC-141). A database restored from a backup
 * holds names the purge had already deleted; this deletes them again before any request is served.
 * Reads already hide expired names, so a failure is logged and does not stop the backend.
 */
@Component
class GateStartupPurge implements SmartLifecycle {

    /** Below the embedded web server's start phase, so this finishes before it listens. */
    static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

    private final GateMaintenance maintenance;
    private final boolean enabled;
    private volatile boolean running;

    GateStartupPurge(GateMaintenance maintenance,
                     @Value("${societix.gate.purge-on-startup:true}") boolean enabled) {
        this.maintenance = maintenance;
        this.enabled = enabled;
    }

    @Override
    public void start() {
        running = true;
        if (!enabled) {
            return;
        }
        try {
            maintenance.runDueWork();
        } catch (RuntimeException exception) {
            LoggerFactory.getLogger(GateStartupPurge.class).atError()
                    .addKeyValue("failureType", exception.getClass().getSimpleName())
                    .log("Gate purge at startup failed; the daily job will retry");
        }
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
