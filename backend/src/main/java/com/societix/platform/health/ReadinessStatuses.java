package com.societix.platform.health;

import org.springframework.boot.health.contributor.Status;

/**
 * Health statuses Societix adds to Spring's (SOC-43). Neither takes the application out of traffic:
 * both answer 200, and they sort after {@code UP} for the overall health so {@code /health} stays up.
 * In the readiness group they sort before {@code UP}, so the readiness status shows them.
 */
public final class ReadinessStatuses {

    /** A notification provider cannot send; deliveries fall back to the next channel or park. */
    public static final Status UNAVAILABLE = new Status("UNAVAILABLE");

    /** Background work is behind, for example the oldest due outbox event is older than its threshold. */
    public static final Status DEGRADED = new Status("DEGRADED");

    private ReadinessStatuses() {}
}
