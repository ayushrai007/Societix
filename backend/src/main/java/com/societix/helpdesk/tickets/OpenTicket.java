package com.societix.helpdesk.tickets;

import java.time.Instant;
import java.util.UUID;

/** An open ticket as another module may see it: no description, so ticket text stays in the ticket. */
public record OpenTicket(
        UUID ticketId,
        String title,
        String category,
        String status,
        UUID raisedByMembershipId,
        UUID assigneeMembershipId,
        Instant createdAt,
        Instant updatedAt) {}
