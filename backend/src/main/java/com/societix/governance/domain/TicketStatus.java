package com.societix.governance.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * A ticket's workflow. OPEN and IN_PROGRESS tickets are open items a committee hands over; a resolved
 * ticket can be reopened until it is closed, and a closed ticket never changes.
 */
public enum TicketStatus {
    OPEN,
    IN_PROGRESS,
    RESOLVED,
    CLOSED;

    public static final Set<TicketStatus> OPEN_STATUSES = Set.copyOf(EnumSet.of(OPEN, IN_PROGRESS));

    public boolean canMoveTo(TicketStatus next) {
        return switch (this) {
            case OPEN -> next == IN_PROGRESS || next == RESOLVED || next == CLOSED;
            case IN_PROGRESS -> next == OPEN || next == RESOLVED || next == CLOSED;
            case RESOLVED -> next == IN_PROGRESS || next == CLOSED;
            case CLOSED -> false;
        };
    }

    public boolean isOpen() {
        return OPEN_STATUSES.contains(this);
    }
}
