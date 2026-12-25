package com.societix.platform.outbox;

import java.time.Instant;
import java.util.Objects;

/**
 * Thrown by a handler that must not run yet, for example a notification inside the society's quiet
 * hours (SOC-33). The dispatch rolls back and the event becomes due again at {@link #until()}. It is
 * not a failure: the attempt count does not rise.
 */
public final class OutboxDeferral extends RuntimeException {

    private final Instant until;

    public OutboxDeferral(Instant until) {
        super("Outbox event deferred", null, false, false);
        this.until = Objects.requireNonNull(until, "until must not be null");
    }

    public Instant until() {
        return until;
    }
}
