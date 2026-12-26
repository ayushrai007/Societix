package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.Category;
import com.societix.helpdesk.internal.TicketCategories;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The ticket categories of the request's verified society (SOC-221). */
@RestController
@RequestMapping("/api/v1/ticket-categories")
public class TicketCategoryController {

    private final TicketCategories categories;
    private final IdempotentCommands idempotent;

    public TicketCategoryController(TicketCategories categories, IdempotentCommands idempotent) {
        this.categories = categories;
        this.idempotent = idempotent;
    }

    /** Every category and subcategory, active or not, by name. */
    @GetMapping
    @PreAuthorize(HelpdeskRequest.TICKET_READERS)
    public Items list() {
        return new Items(categories.all(RequestTenantContext.require()));
    }

    @GetMapping("/{categoryId}")
    @PreAuthorize(HelpdeskRequest.TICKET_READERS)
    public Category get(@PathVariable UUID categoryId) {
        return categories.one(RequestTenantContext.require(), categoryId);
    }

    @PostMapping
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public ResponseEntity<Category> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody TicketCommands.NewCategory request) {
        UUID tenant = RequestTenantContext.require();
        return idempotent.run(tenant, "POST /api/v1/ticket-categories", idempotencyKey,
                List.of(HelpdeskRequest.userId(jwt), request), Category.class, () -> {
                    Category category = categories.create(tenant, request.name(), request.parentId());
                    return ResponseEntity.created(URI.create("/api/v1/ticket-categories/" + category.id())).body(category);
                });
    }

    @PatchMapping("/{categoryId}")
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public Category change(@PathVariable UUID categoryId, @Valid @RequestBody TicketCommands.CategoryChange request) {
        return categories.change(RequestTenantContext.require(), categoryId, request.name(), request.active());
    }

    public record Items(List<Category> items) {}
}
