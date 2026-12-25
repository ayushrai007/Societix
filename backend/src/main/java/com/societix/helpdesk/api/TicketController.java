package com.societix.helpdesk.api;

import com.societix.helpdesk.domain.TicketStatus;
import com.societix.helpdesk.internal.TicketService;
import com.societix.platform.files.StoredFiles.DownloadGrant;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Resident and committee tickets (SOC-164, SOC-221), always in the request's verified society. */
@RestController
@RequestMapping("/api/v1/tickets")
public class TicketController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final TicketService tickets;
    private final IdempotentCommands idempotent;

    public TicketController(TicketService tickets, IdempotentCommands idempotent) {
        this.tickets = tickets;
        this.idempotent = idempotent;
    }

    /** With an {@code Idempotency-Key}, a repeat of the same request returns the first ticket and raises nothing. */
    @PostMapping
    @PreAuthorize(HelpdeskRequest.TICKET_RAISERS)
    public ResponseEntity<TicketResponse> raise(
            @AuthenticationPrincipal Jwt jwt,
            Authentication authentication,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @Valid @RequestBody RaiseTicketRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID user = HelpdeskRequest.userId(jwt);
        boolean committee = HelpdeskRequest.committee(authentication);
        if (idempotencyKey == null) {
            return raised(tenant, user, committee, request);
        }
        return idempotent.run(tenant, "POST /api/v1/tickets", idempotencyKey, List.of(user, request),
                TicketResponse.class, () -> raised(tenant, user, committee, request));
    }

    private ResponseEntity<TicketResponse> raised(UUID tenant, UUID user, boolean committee, RaiseTicketRequest request) {
        TicketResponse response = TicketResponse.detail(tickets.raise(tenant, user, committee, request.toNewTicket()));
        return ResponseEntity.created(URI.create("/api/v1/tickets/" + response.id())).body(response);
    }

    /** Tickets in the given statuses; without {@code status}, the open ones. */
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

    /** The COMMUNITY tickets, which every approved member may read. */
    @GetMapping("/community")
    @PreAuthorize(HelpdeskRequest.TICKET_READERS)
    public TicketPage<TicketResponse> community(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        HelpdeskRequest.requireValidPage(page, size);
        return TicketPage.of(
                tickets.pageCommunity(RequestTenantContext.require(), HelpdeskRequest.userId(jwt), page, size),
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

    /** Kept for existing clients; it does not check the ticket's version. New clients use {@code /transitions}. */
    @PutMapping("/{ticketId}/status")
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public TicketResponse changeStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID ticketId,
            @Valid @RequestBody ChangeTicketStatusRequest request) {
        return TicketResponse.detail(tickets.changeStatus(
                RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, request.status(), request.note(),
                null));
    }

    /** Moves a ticket to {@code target}, refused when the ticket has changed since the expected version. */
    @PostMapping("/{ticketId}/transitions")
    @PreAuthorize(HelpdeskRequest.COMMITTEE)
    public TicketResponse transition(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID ticketId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @Valid @RequestBody TicketCommands.Transition request) {
        return TicketResponse.detail(tickets.changeStatus(
                RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, request.target(), request.reason(),
                ExpectedVersion.of(request.expectedVersion(), ifMatch)));
    }

    /** A comment from the reporter or the committee. A repeat under the same key adds nothing. */
    @PostMapping("/{ticketId}/comments")
    @PreAuthorize(HelpdeskRequest.TICKET_RAISERS)
    public ResponseEntity<TicketResponse> comment(
            @AuthenticationPrincipal Jwt jwt,
            Authentication authentication,
            @PathVariable UUID ticketId,
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody TicketCommands.Comment request) {
        UUID tenant = RequestTenantContext.require();
        UUID user = HelpdeskRequest.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/tickets/{ticketId}/comments", idempotencyKey,
                List.of(user, ticketId, request), TicketResponse.class, () -> ResponseEntity.ok(TicketResponse.detail(
                        tickets.comment(tenant, user, ticketId, HelpdeskRequest.committee(authentication), request.body(),
                                request.attachmentFileIds()))));
    }

    /** The reporter reopens a closed ticket, within the society's reopen window. */
    @PostMapping("/{ticketId}/reopen")
    @PreAuthorize(HelpdeskRequest.TICKET_RAISERS)
    public TicketResponse reopen(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID ticketId, @Valid @RequestBody TicketCommands.Reopen request) {
        return TicketResponse.detail(
                tickets.reopen(RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, request.reason()));
    }

    /** A download link, valid for five minutes, for a file of a ticket the caller may read. */
    @PostMapping("/{ticketId}/attachments/{fileId}/download")
    @PreAuthorize(HelpdeskRequest.TICKET_READERS)
    public DownloadGrant download(
            @AuthenticationPrincipal Jwt jwt,
            Authentication authentication,
            @PathVariable UUID ticketId,
            @PathVariable UUID fileId) {
        return tickets.attachment(RequestTenantContext.require(), HelpdeskRequest.userId(jwt), ticketId, fileId,
                HelpdeskRequest.committeeOrAuditor(authentication));
    }
}
