package com.societix.governance.api;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** The committee member, by membership id, who takes the ticket. */
public record AssignTicketRequest(@NotNull UUID assigneeMembershipId) {}
