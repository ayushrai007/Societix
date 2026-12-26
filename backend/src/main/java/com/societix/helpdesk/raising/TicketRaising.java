package com.societix.helpdesk.raising;

import java.util.UUID;

/** Raises a helpdesk ticket on behalf of another module, in the caller's transaction. */
public interface TicketRaising {

    /**
     * Raises a maintenance ticket reported by {@code userId}, who must be an approved member of the
     * society. It goes through the same path as a ticket a member raises, so it has the same history
     * and events. Returns the ticket's id.
     */
    UUID raiseMaintenanceTicket(UUID societyId, UUID userId, String title, String description);
}
