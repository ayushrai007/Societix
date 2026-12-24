package com.societix.helpdesk.tickets;

import java.util.List;

/** Reads the society's open tickets in the caller's transaction, under the society bound for RLS. */
public interface OpenTickets {

    /** Every ticket that is not {@code CLOSED}, oldest first. Ticket descriptions are not included. */
    List<OpenTicket> allOpen();
}
