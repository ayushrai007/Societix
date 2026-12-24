package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.TicketStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ChangeTicketStatusRequest(@NotNull TicketStatus status, @Size(max = 1000) String note) {}
