package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.TicketPriority;
import com.societix.helpdesk.domain.TicketVisibility;
import com.societix.helpdesk.internal.TicketService.NewTicket;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/**
 * A new ticket. Give {@code categoryId}; {@code category}, the name of a top-level category, is still
 * accepted from clients written before categories became rows. Give {@code unitId} for a unit or
 * {@code locationLabel} for a common area.
 */
public record RaiseTicketRequest(
        @NotBlank @Size(max = 200) String title,
        @NotBlank @Size(max = 4000) String description,
        UUID categoryId,
        @Size(max = 80) String category,
        UUID subcategoryId,
        UUID unitId,
        @Size(max = 120) String locationLabel,
        TicketPriority priority,
        TicketVisibility visibility,
        @Size(max = 10) List<UUID> attachmentFileIds) {

    NewTicket toNewTicket() {
        return new NewTicket(title, description, categoryId, category, subcategoryId, unitId, locationLabel, priority,
                visibility, attachmentFileIds);
    }
}
