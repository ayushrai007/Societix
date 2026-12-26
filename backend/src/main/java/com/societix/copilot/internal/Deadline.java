package com.societix.copilot.internal;

import java.time.Duration;

/**
 * The moment, on the monotonic clock ({@link System#nanoTime()}), by which one stage of a copilot answer
 * must have finished. The answer service hands one to retrieval and to the safe query, and each stage
 * enforces it itself: database statements through {@link StatementTimeout}, the embedding by waiting on it
 * no longer than what is left.
 */
public record Deadline(long nanoTime) {

    /** A deadline {@code budget} from now. */
    public static Deadline after(Duration budget) {
        return new Deadline(System.nanoTime() + budget.toNanos());
    }

    /** What is left until the deadline, or zero once it has passed. */
    public Duration remaining() {
        long nanos = nanoTime - System.nanoTime();
        return nanos <= 0 ? Duration.ZERO : Duration.ofNanos(nanos);
    }

    /** Whether less than {@code least} is left. */
    public boolean leavesLessThan(Duration least) {
        return remaining().compareTo(least) < 0;
    }
}
