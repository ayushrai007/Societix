package com.societix.helpdesk.domain;

/** Who may read a ticket besides its reporter and the committee. */
public enum TicketVisibility {
    /** Nobody else. */
    PRIVATE,
    /** Every approved member of the society. Only a common-area ticket can be this. */
    COMMUNITY
}
