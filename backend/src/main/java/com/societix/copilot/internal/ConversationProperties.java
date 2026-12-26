package com.societix.copilot.internal;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code societix.copilot.conversations.*}: copilot conversations (SOC-181 part 3,
 * docs/api/copilot-conversations.md).
 *
 * @param retention how long after its last message a conversation, its messages and its ticket drafts
 *     are kept; at most 90 days
 * @param pendingGrace how long a new turn waits for this instance's worker before the sweep may pick it up
 * @param processingLease how long a worker holds a turn before the sweep may give it to another
 * @param maxAttempts tries per turn before it is answered as unavailable
 * @param maxConcurrentTurns turns this instance answers at once; a turn beyond that waits for the sweep
 */
@ConfigurationProperties("societix.copilot.conversations")
record ConversationProperties(
        @DefaultValue("P30D") Duration retention,
        @DefaultValue("PT10S") Duration pendingGrace,
        @DefaultValue("PT30S") Duration processingLease,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("32") int maxConcurrentTurns) {

    static final Duration MAX_RETENTION = Duration.ofDays(90);

    ConversationProperties {
        if (retention == null || retention.isNegative() || retention.isZero() || retention.compareTo(MAX_RETENTION) > 0) {
            throw new IllegalStateException("societix.copilot.conversations.retention must be positive and at most 90 days");
        }
        if (pendingGrace == null || pendingGrace.isNegative() || pendingGrace.isZero()) {
            throw new IllegalStateException("societix.copilot.conversations.pending-grace must be positive");
        }
        if (processingLease == null || processingLease.compareTo(Duration.ofSeconds(5)) < 0) {
            throw new IllegalStateException(
                    "societix.copilot.conversations.processing-lease must be at least 5 seconds, longer than an answer");
        }
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw new IllegalStateException("societix.copilot.conversations.max-attempts must be between 1 and 10");
        }
        if (maxConcurrentTurns < 1) {
            throw new IllegalStateException("societix.copilot.conversations.max-concurrent-turns must be positive");
        }
    }
}
