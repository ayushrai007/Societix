package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.TicketStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/** The bodies of the ticket commands added by SOC-221. */
final class TicketCommands {

    private TicketCommands() {}

    record Comment(@NotBlank @Size(max = 4000) String body, @Size(max = 10) List<UUID> attachmentFileIds) {}

    /** {@code expectedVersion} may instead be sent as an {@code If-Match} header. */
    record Transition(@NotNull TicketStatus target, @Size(max = 1000) String reason, @PositiveOrZero Long expectedVersion) {}

    record Reopen(@NotBlank @Size(max = 1000) String reason) {}

    record NewCategory(@NotBlank @Size(max = 80) String name, UUID parentId) {}

    /** A field left out keeps its value. */
    record CategoryChange(
            @Size(max = 80) @jakarta.validation.constraints.Pattern(regexp = "(?s).*\\S.*", message = "must not be blank")
            String name,
            Boolean active) {}
}
