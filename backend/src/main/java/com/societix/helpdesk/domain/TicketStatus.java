package com.societix.helpdesk.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * A ticket's workflow (SOC-221): OPEN, ASSIGNED, IN_PROGRESS and PAUSED, RESOLVED, CLOSED, and
 * REOPENED when its reporter brings a closed ticket back. Everything but RESOLVED and CLOSED is an
 * open item a committee hands over.
 */
public enum TicketStatus {
    OPEN,
    ASSIGNED,
    IN_PROGRESS,
    PAUSED,
    RESOLVED,
    CLOSED,
    REOPENED;

    public static final Set<TicketStatus> OPEN_STATUSES =
            Set.copyOf(EnumSet.of(OPEN, ASSIGNED, IN_PROGRESS, PAUSED, REOPENED));

    /**
     * Whether the committee may move a ticket from this status to {@code next}. ASSIGNED is reached
     * by assigning the ticket and REOPENED by its reporter, so neither is a target here.
     */
    public boolean canMoveTo(TicketStatus next) {
        return switch (this) {
            case OPEN, ASSIGNED, REOPENED -> next == IN_PROGRESS || next == RESOLVED || next == CLOSED;
            case IN_PROGRESS -> next == PAUSED || next == RESOLVED || next == CLOSED;
            case PAUSED -> next == IN_PROGRESS || next == CLOSED;
            case RESOLVED -> next == IN_PROGRESS || next == CLOSED;
            case CLOSED -> false;
        };
    }

    public boolean isOpen() {
        return OPEN_STATUSES.contains(this);
    }
}
