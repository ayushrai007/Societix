package com.societix.helpdesk.raising;

import java.util.List;
import java.util.UUID;

/**
 * Raises a helpdesk ticket for an approved member, joining the caller's transaction, exactly as
 * {@code POST /api/v1/tickets} does: the same history row and {@code helpdesk.ticket.raised} event.
 */
public interface TicketRaising {

    /** The longest title and description a ticket takes. */
    int MAX_TITLE_LENGTH = 200;
    int MAX_DESCRIPTION_LENGTH = 4000;

    /** The category names a ticket may have, in display order. */
    List<String> categories();

    /**
     * Raises a ticket as the member {@code userId} of {@code societyId}.
     *
     * @return the new ticket's id
     * @throws IllegalArgumentException if the category is not one of {@link #categories()}, or the title
     *     or description is blank or too long
     */
    UUID raise(UUID societyId, UUID userId, String title, String description, String category);
}
