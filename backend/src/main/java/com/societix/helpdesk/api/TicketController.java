package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.TicketStatus;
import com.societix.helpdesk.internal.TicketService;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Resident and committee tickets (SOC-164), always in the request's verified society. */
@RestController
@RequestMapping("/api/v1/tickets")
public class TicketController {

    private final TicketService tickets;

    public TicketController(TicketService tickets) {
        this.tickets = tickets;
    }

    @PostMapping
    @PreAuthorize(HelpdeskRequest.TICKET_RAISERS)
    public ResponseEntity<TicketResponse> raise(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RaiseTicketRequest request) {
        TicketResponse response = TicketResponse.detail(tickets.raise(
                RequestTenantContext.require(),
                HelpdeskRequest.userId(jwt),
                request.title(),
                request.description(),
                request.category()));
        return ResponseEntity.created(URI.create("/api/v1/tickets/" + response.id())).body(response);
    }

    /** Tickets in the given statuses; without {@code status}, the open ones (OPEN and IN_PROGRESS). */
    @GetMapping
    @PreAuthorize(HelpdeskRequest.COMMITTEE_OR_AUDITOR)
    public TicketPage<TicketResponse> list(
            @RequestParam(name = "status", required = false) Set<TicketStatus> statuses,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        HelpdeskRequest.requireValidPage(page, size);
        return TicketPage.of(
                tickets.pageByStatus(RequestTenantContext.require(), statuses == null ? Set.of() : statuses, page, size),
                page,
                size,
                TicketResponse::summary);
    }

    @GetMapping("/mine")
    @PreAuthorize(HelpdeskRequest.TICKET_RAISERS)
    public TicketPage<TicketResponse> mine(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        HelpdeskRequest.requireValidPage(page, size);
        return TicketPage.of(
                tickets.pageMine(RequestTenantContext.require(), HelpdeskRequest.userId(jwt), page, size),
                page,
                size,
                TicketResponse::summary);
    }

    @GetMapping("/{ticketId}")
    @PreAuthorize(HelpdeskRequest.TICKET_READERS)
    public TicketResponse get(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID ticketId) {
        return TicketResponse.detail(tickets.get(
                RequestTenantContext.require(),
                HelpdeskRequest.userId(jwt),
                ticketId,
                HelpdeskRequest.committeeOrAuditor(authentication)));
    }

    @PutMapping("/{ticketId}/assignee")
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public TicketResponse assign(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID ticketId, @Valid @RequestBody AssignTicketRequest request) {
        return TicketResponse.detail(tickets.assign(
                RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, request.assigneeMembershipId()));
    }

    @PutMapping("/{ticketId}/status")
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public TicketResponse changeStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID ticketId,
            @Valid @RequestBody ChangeTicketStatusRequest request) {
        return TicketResponse.detail(tickets.changeStatus(
                RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, request.status(), request.note()));
    }
}
