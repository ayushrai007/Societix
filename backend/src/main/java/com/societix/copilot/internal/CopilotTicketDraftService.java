package com.societix.copilot.internal;

import com.societix.copilot.data.ConversationRepository;
import com.societix.copilot.data.ConversationRepository.Draft;
import com.societix.copilot.data.ConversationRepository.Message;
import com.societix.copilot.domain.TicketDraftRules;
import com.societix.helpdesk.raising.TicketRaising;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.TenantSql;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Helpdesk ticket drafts from a copilot conversation (SOC-181 part 3, AI-03). The member asks for a draft
 * from one of their own answered questions; it is suggested by fixed rules from their question alone
 * ({@link TicketDraftRules}), never by the model and never with the assistant's replies. Only the member's
 * explicit confirmation, with the title, description and category they confirm, raises a ticket, through
 * the helpdesk's own {@link TicketRaising} in the same transaction (DNC-13: the assistant never raises a
 * ticket by itself, and the conversation is never pasted into it).
 *
 * <p>A draft's suggested text is stored encrypted only while it is a draft; once confirmed or discarded it
 * is cleared, and the ticket holds what the member confirmed. Drafts are deleted with their conversation.
 */
@Service
public class CopilotTicketDraftService {

    private final ConversationRepository conversations;
    private final CopilotConversationService conversationAccess;
    private final CopilotTextProtector protector;
    private final TicketRaising tickets;
    private final TenantSql tenantSql;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;

    CopilotTicketDraftService(ConversationRepository conversations, CopilotConversationService conversationAccess,
                              CopilotTextProtector protector, TicketRaising tickets, TenantSql tenantSql,
                              PlatformTransactionManager transactions) {
        this.conversations = conversations;
        this.conversationAccess = conversationAccess;
        this.protector = protector;
        this.tickets = tickets;
        this.tenantSql = tenantSql;
        this.writes = new TransactionTemplate(transactions);
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
    }

    /** A draft as its owner sees it. Title and description are present only while it is a draft. */
    public record DraftView(UUID id, UUID conversationId, UUID messageId, String status, String title,
                            String description, String category, List<String> categories, UUID ticketId,
                            Instant createdAt, Instant decidedAt) {

        @Override
        public String toString() {
            return "DraftView[id=" + id + ", status=" + status + ", category=" + category + "]";
        }
    }

    /** A draft and whether this call made it (false: the question's open or confirmed draft already existed). */
    public record Drafted(DraftView draft, boolean created) {}

    /**
     * Drafts a ticket from one of the caller's answered questions in their conversation. Asking again for
     * the same question returns its open or confirmed draft.
     */
    public Drafted draft(UUID tenant, UUID identity, UUID conversationId, UUID messageId) {
        conversationAccess.requireProtector();
        if (messageId == null) {
            throw new BadRequestException("Invalid ticket draft", "messageId is required",
                    CopilotConversationException.TICKET_DRAFT);
        }
        try {
            return writes.execute(status -> draftOnce(tenant, identity, conversationId, messageId));
        } catch (DuplicateKeyException race) {
            // Drafted at the same moment by another request: that one is the draft.
            return writes.execute(status -> draftOnce(tenant, identity, conversationId, messageId));
        }
    }

    private Drafted draftOnce(UUID tenant, UUID identity, UUID conversationId, UUID messageId) {
        tenantSql.setTenant(tenant);
        UUID membership = conversationAccess.owned(tenant, identity, conversationId).membershipId();
        Message question = conversations.findMessage(tenant, conversationId, messageId)
                .filter(found -> "USER".equals(found.author()))
                .orElseThrow(CopilotConversationException::messageNotFound);
        var existing = conversations.liveDraftFor(tenant, messageId);
        if (existing.isPresent()) {
            return new Drafted(view(existing.get()), false);
        }
        if (!"DONE".equals(question.turnStatus())) {
            throw CopilotConversationException.draftConflict("The question is still being answered");
        }
        TicketDraftRules.Suggestion suggestion = TicketDraftRules.suggest(
                protector.decrypt(CopilotTextProtector.Kind.MESSAGE, question.bodyEnc()), tickets.categories());
        Draft draft = new Draft(UUID.randomUUID(), conversationId, messageId, membership, "DRAFT",
                protector.encrypt(CopilotTextProtector.Kind.TICKET_DRAFT, suggestion.title()),
                protector.encrypt(CopilotTextProtector.Kind.TICKET_DRAFT, suggestion.description()),
                suggestion.category(), null, null, null);
        conversations.insertDraft(tenant, draft);
        return new Drafted(view(conversations.findDraft(tenant, draft.id()).orElseThrow()), true);
    }

    public DraftView get(UUID tenant, UUID identity, UUID draftId) {
        conversationAccess.requireProtector();
        return reads.execute(status -> {
            tenantSql.setTenant(tenant);
            return view(owned(tenant, identity, conversations.findDraft(tenant, draftId).orElse(null)));
        });
    }

    /**
     * Raises the ticket with exactly what the member confirmed. Confirming a confirmed draft again returns
     * it with its ticket and raises nothing; a discarded draft cannot be confirmed.
     */
    public DraftView confirm(UUID tenant, UUID identity, UUID draftId, String title, String description,
                             String category) {
        conversationAccess.requireProtector();
        return writes.execute(status -> {
            tenantSql.setTenant(tenant);
            Draft draft = owned(tenant, identity, conversations.lockDraft(tenant, draftId).orElse(null));
            if ("CONFIRMED".equals(draft.status())) {
                return view(draft);
            }
            if (!"DRAFT".equals(draft.status())) {
                throw CopilotConversationException.draftConflict("A discarded ticket draft cannot be confirmed");
            }
            String confirmedTitle = required(title, "title", TicketRaising.MAX_TITLE_LENGTH);
            String confirmedDescription = required(description, "description", TicketRaising.MAX_DESCRIPTION_LENGTH);
            if (category == null || !tickets.categories().contains(category)) {
                throw new BadRequestException("Invalid ticket draft",
                        "category must be one of " + String.join(", ", tickets.categories()),
                        CopilotConversationException.TICKET_DRAFT);
            }
            UUID ticket = tickets.raise(tenant, identity, confirmedTitle, confirmedDescription, category);
            conversations.confirmDraft(tenant, draftId, ticket);
            return view(conversations.findDraft(tenant, draftId).orElseThrow());
        });
    }

    /** Discards an open draft; discarding one already discarded changes nothing. */
    public void discard(UUID tenant, UUID identity, UUID draftId) {
        conversationAccess.requireProtector();
        writes.executeWithoutResult(status -> {
            tenantSql.setTenant(tenant);
            Draft draft = owned(tenant, identity, conversations.lockDraft(tenant, draftId).orElse(null));
            if ("CONFIRMED".equals(draft.status())) {
                throw CopilotConversationException.draftConflict("A confirmed ticket draft cannot be discarded");
            }
            conversations.discardDraft(tenant, draftId);
        });
    }

    /** The draft, if the caller made it; otherwise 404, in this society or any other. */
    private Draft owned(UUID tenant, UUID identity, Draft draft) {
        UUID membership = conversationAccess.membership(tenant, identity);
        if (draft == null || !draft.membershipId().equals(membership)) {
            throw CopilotConversationException.draftNotFound();
        }
        return draft;
    }

    private static String required(String value, String field, int max) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty() || text.length() > max) {
            throw new BadRequestException("Invalid ticket draft",
                    field + " must be between 1 and " + max + " characters", CopilotConversationException.TICKET_DRAFT);
        }
        return text;
    }

    private DraftView view(Draft draft) {
        return new DraftView(draft.id(), draft.conversationId(), draft.messageId(), draft.status(),
                draft.titleEnc() == null ? null : protector.decrypt(CopilotTextProtector.Kind.TICKET_DRAFT, draft.titleEnc()),
                draft.descriptionEnc() == null ? null
                        : protector.decrypt(CopilotTextProtector.Kind.TICKET_DRAFT, draft.descriptionEnc()),
                draft.category(), tickets.categories(), draft.ticketId(), draft.createdAt(), draft.decidedAt());
    }
}
