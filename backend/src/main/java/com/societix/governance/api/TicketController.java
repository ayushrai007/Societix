package com.societix.governance.api;

import com.societix.governance.domain.TicketStatus;
import com.societix.governance.internal.TicketService;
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
    @PreAuthorize(GovernanceRequest.TICKET_RAISERS)
    public ResponseEntity<TicketResponse> raise(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RaiseTicketRequest request) {
        TicketResponse response = TicketResponse.detail(tickets.raise(
                RequestTenantContext.require(),
                GovernanceRequest.userId(jwt),
                request.title(),
                request.description(),
                request.category()));
        return ResponseEntity.created(URI.create("/api/v1/tickets/" + response.id())).body(response);
    }

    /** Tickets in the given statuses; without {@code status}, the open ones (OPEN and IN_PROGRESS). */
    @GetMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE_OR_AUDITOR)
    public GovernancePage<TicketResponse> list(
            @RequestParam(name = "status", required = false) Set<TicketStatus> statuses,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(
                tickets.pageByStatus(RequestTenantContext.require(), statuses == null ? Set.of() : statuses, page, size),
                page,
                size,
                TicketResponse::summary);
    }

    @GetMapping("/mine")
    @PreAuthorize(GovernanceRequest.TICKET_RAISERS)
    public GovernancePage<TicketResponse> mine(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        GovernanceRequest.requireValidPage(page, size);
        return GovernancePage.of(
                tickets.pageMine(RequestTenantContext.require(), GovernanceRequest.userId(jwt), page, size),
                page,
                size,
                TicketResponse::summary);
    }

    @GetMapping("/{ticketId}")
    @PreAuthorize(GovernanceRequest.TICKET_READERS)
    public TicketResponse get(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID ticketId) {
        return TicketResponse.detail(tickets.get(
                RequestTenantContext.require(),
                GovernanceRequest.userId(jwt),
                ticketId,
                GovernanceRequest.committeeOrAuditor(authentication)));
    }

    @PutMapping("/{ticketId}/assignee")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public TicketResponse assign(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID ticketId, @Valid @RequestBody AssignTicketRequest request) {
        return TicketResponse.detail(tickets.assign(
                RequestTenantContext.require(), GovernanceRequest.userId(jwt), ticketId, request.assigneeMembershipId()));
    }

    @PutMapping("/{ticketId}/status")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public TicketResponse changeStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID ticketId,
            @Valid @RequestBody ChangeTicketStatusRequest request) {
        return TicketResponse.detail(tickets.changeStatus(
                RequestTenantContext.require(), GovernanceRequest.userId(jwt), ticketId, request.status(), request.note()));
    }
}
