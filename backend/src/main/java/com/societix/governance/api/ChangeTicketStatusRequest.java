package com.societix.governance.api;

import com.societix.governance.domain.TicketStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ChangeTicketStatusRequest(@NotNull TicketStatus status, @Size(max = 1000) String note) {}
