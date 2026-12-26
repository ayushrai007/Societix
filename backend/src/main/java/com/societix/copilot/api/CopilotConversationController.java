package com.societix.copilot.api;

import com.societix.copilot.internal.CopilotConversationService;
import com.societix.copilot.internal.CopilotTicketDraftService;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Copilot conversations and ticket drafts (SOC-181 part 3, docs/api/copilot-conversations.md). The
 * society, the caller and their roles come only from the verified token. The members who may ask
 * {@code /answers} may hold a conversation; drafting and confirming a helpdesk ticket also needs a role
 * that may raise one.
 */
@RestController
@RequestMapping("/api/v1/copilot")
public class CopilotConversationController {

    private static final String ROLE = "T(com.societix.platform.identity.domain.Role).";

    /** Who may raise a helpdesk ticket and also ask the copilot: the ticket raisers. */
    static final String TICKET_DRAFTERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name())";

    private final CopilotConversationService conversations;
    private final CopilotTicketDraftService drafts;
    private final IdempotentCommands idempotent;

    public CopilotConversationController(CopilotConversationService conversations, CopilotTicketDraftService drafts,
                                         IdempotentCommands idempotent) {
        this.conversations = conversations;
        this.drafts = drafts;
        this.idempotent = idempotent;
    }

    public record ConversationResponse(UUID id, Instant startedAt, Instant lastMessageAt, Instant deleteAfter) {}

    public record MessageRequest(String text, UUID clientMessageId) {}

    public record TicketDraftRequest(UUID messageId) {}

    public record ConfirmTicketDraftRequest(String title, String description, String category) {}

    @PostMapping(path = "/conversations")
    @PreAuthorize(KnowledgeSearchController.MEMBERS)
    public ResponseEntity<ConversationResponse> start(@AuthenticationPrincipal Jwt jwt,
                                                      @RequestHeader("Idempotency-Key") String idempotencyKey) {
        UUID tenant = RequestTenantContext.require();
        UUID identity = userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/copilot/conversations", idempotencyKey, List.of(identity),
                ConversationResponse.class, () -> {
                    CopilotConversationService.ConversationView view = conversations.start(tenant, identity);
                    return ResponseEntity.created(URI.create("/api/v1/copilot/conversations/" + view.id()))
                            .body(new ConversationResponse(view.id(), view.startedAt(), view.lastMessageAt(),
                                    view.deleteAfter()));
                });
    }

    @GetMapping("/conversations/{conversationId}")
    @PreAuthorize(KnowledgeSearchController.MEMBERS)
    public ConversationResponse conversation(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID conversationId) {
        CopilotConversationService.ConversationView view =
                conversations.get(RequestTenantContext.require(), userId(jwt), conversationId);
        return new ConversationResponse(view.id(), view.startedAt(), view.lastMessageAt(), view.deleteAfter());
    }

    /** Accepts a turn ({@code 202}); its reply appears in {@code GET .../messages?after=} once answered. */
    @PostMapping(path = "/conversations/{conversationId}/messages", consumes = "application/json")
    @PreAuthorize(KnowledgeSearchController.MEMBERS)
    public ResponseEntity<CopilotConversationService.MessageView> send(
            @AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID conversationId,
            @RequestBody(required = false) MessageRequest request) {
        CopilotConversationService.Accepted accepted = conversations.send(RequestTenantContext.require(), userId(jwt),
                roles(authentication), authorizationVersion(jwt), conversationId,
                request == null ? null : request.text(), request == null ? null : request.clientMessageId());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(URI.create("/api/v1/copilot/conversations/" + conversationId + "/messages?after="
                        + accepted.turn().seq()));
        if (accepted.replayed()) {
            response.header(IdempotentCommands.REPLAYED_HEADER, "true");
        }
        return response.body(accepted.turn());
    }

    @GetMapping("/conversations/{conversationId}/messages")
    @PreAuthorize(KnowledgeSearchController.MEMBERS)
    public CopilotConversationService.MessagePage messages(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID conversationId,
            @RequestParam(name = "after", defaultValue = "0") int after,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return conversations.messages(RequestTenantContext.require(), userId(jwt), conversationId, after,
                Cursors.limit(limit));
    }

    /** Drafts a helpdesk ticket from one of the caller's questions; {@code 201} when new, {@code 200} when it existed. */
    @PostMapping(path = "/conversations/{conversationId}/ticket-drafts", consumes = "application/json")
    @PreAuthorize(TICKET_DRAFTERS)
    public ResponseEntity<CopilotTicketDraftService.DraftView> draft(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID conversationId,
            @RequestBody(required = false) TicketDraftRequest request) {
        CopilotTicketDraftService.Drafted drafted = drafts.draft(RequestTenantContext.require(), userId(jwt),
                conversationId, request == null ? null : request.messageId());
        URI location = URI.create("/api/v1/copilot/ticket-drafts/" + drafted.draft().id());
        return drafted.created() ? ResponseEntity.created(location).body(drafted.draft())
                : ResponseEntity.ok().location(location).body(drafted.draft());
    }

    @GetMapping("/ticket-drafts/{draftId}")
    @PreAuthorize(TICKET_DRAFTERS)
    public CopilotTicketDraftService.DraftView getDraft(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID draftId) {
        return drafts.get(RequestTenantContext.require(), userId(jwt), draftId);
    }

    /** Raises the helpdesk ticket with what the member confirmed; the only way a draft becomes a ticket. */
    @PostMapping(path = "/ticket-drafts/{draftId}/confirm", consumes = "application/json")
    @PreAuthorize(TICKET_DRAFTERS)
    public CopilotTicketDraftService.DraftView confirm(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID draftId,
                                                       @RequestBody(required = false) ConfirmTicketDraftRequest request) {
        return drafts.confirm(RequestTenantContext.require(), userId(jwt), draftId,
                request == null ? null : request.title(), request == null ? null : request.description(),
                request == null ? null : request.category());
    }

    @DeleteMapping("/ticket-drafts/{draftId}")
    @PreAuthorize(TICKET_DRAFTERS)
    public ResponseEntity<Void> discard(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID draftId) {
        drafts.discard(RequestTenantContext.require(), userId(jwt), draftId);
        return ResponseEntity.noContent().build();
    }

    private static UUID userId(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getClaimAsString("userId"));
        } catch (RuntimeException invalid) {
            throw new AccessDeniedException("A valid society user is required");
        }
    }

    private static long authorizationVersion(Jwt jwt) {
        Object version = jwt.getClaim("authorizationVersion");
        if (version instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(version));
        } catch (NumberFormatException invalid) {
            throw new AccessDeniedException("A valid authorization version is required");
        }
    }

    /** The caller's society roles from the verified token. */
    private static Set<Role> roles(Authentication authentication) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String name = authority.getAuthority();
            if (name != null && name.startsWith("ROLE_")) {
                Role.fromClaim(name.substring("ROLE_".length())).ifPresent(roles::add);
            }
        }
        return roles;
    }
}
