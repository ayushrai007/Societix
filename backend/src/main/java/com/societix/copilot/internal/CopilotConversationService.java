package com.societix.copilot.internal;

import com.societix.copilot.data.ConversationRepository;
import com.societix.copilot.data.ConversationRepository.Conversation;
import com.societix.copilot.data.ConversationRepository.Message;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.idempotency.IdempotentCommands;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Copilot conversations and their messages (SOC-181 part 3, AI-02). A member starts a conversation and
 * sends turns to it; each turn is accepted at once ({@code 202}), deduplicated by the client's message id,
 * and answered by {@link CopilotTurnWorker} with the {@code /answers} engine. Only the member who started a
 * conversation may read it or add to it; to anyone else, in their society or another, it does not exist.
 *
 * <p>What the member typed and the replies they were shown are stored encrypted, for
 * {@code societix.copilot.conversations.retention} after the last message (30 days by default), and then
 * deleted by {@link ConversationRetentionJob}. The masked question sent to the model is never stored.
 */
@Service
public class CopilotConversationService {

    static final String MESSAGE_SUFFIX = "COPILOT-MESSAGE";

    private final ConversationRepository conversations;
    private final CopilotTextProtector protector;
    private final CopilotAnswerService answers;
    private final CopilotTurnWorker worker;
    private final ConversationProperties settings;
    private final MembershipAccess memberships;
    private final TenantSql tenantSql;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final JsonMapper json;

    CopilotConversationService(ConversationRepository conversations, CopilotTextProtector protector,
                               CopilotAnswerService answers, CopilotTurnWorker worker, ConversationProperties settings,
                               MembershipAccess memberships, TenantSql tenantSql, PlatformTransactionManager transactions,
                               JsonMapper json) {
        this.conversations = conversations;
        this.protector = protector;
        this.answers = answers;
        this.worker = worker;
        this.settings = settings;
        this.memberships = memberships;
        this.tenantSql = tenantSql;
        this.writes = new TransactionTemplate(transactions);
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
        this.json = json;
    }

    /** A conversation as its owner sees it. */
    public record ConversationView(UUID id, Instant startedAt, Instant lastMessageAt, Instant deleteAfter) {}

    /**
     * One message as its owner sees it. A member's turn has {@code clientMessageId} and {@code turnStatus};
     * a reply has {@code replyTo} and the answer's {@code status}, {@code reason}, {@code message},
     * {@code handoff}, {@code citations} and {@code figures}, as {@code POST /api/v1/copilot/answers} returns them.
     */
    public record MessageView(UUID id, int seq, String author, String text, Instant createdAt, UUID clientMessageId,
                              String turnStatus, UUID replyTo, String status, String reason, String message,
                              String handoff, JsonNode citations, JsonNode figures) {

        @Override
        public String toString() {
            return "MessageView[id=" + id + ", seq=" + seq + ", author=" + author + "]";
        }
    }

    /** A turn accepted for answering; {@code replayed} when the same client message id was sent before. */
    public record Accepted(MessageView turn, boolean replayed) {}

    /** A page of messages; {@code nextAfter} is the {@code after} for the next page, or null at the end. */
    public record MessagePage(List<MessageView> items, Integer nextAfter) {}

    /** Starts a conversation for the caller. */
    public ConversationView start(UUID tenant, UUID identity) {
        requireProtector();
        return writes.execute(status -> {
            tenantSql.setTenant(tenant);
            UUID membership = membership(tenant, identity);
            Instant now = Instant.now();
            Conversation conversation = new Conversation(UUID.randomUUID(), membership, identity, now, now,
                    now.plus(settings.retention()));
            conversations.insertConversation(tenant, conversation);
            return view(conversation);
        });
    }

    /**
     * Accepts a turn. A turn already sent with this client message id is returned as it is now, and not
     * sent again; the same id with other text is {@code 409 SOC-409-IDEMPOTENCY-CONFLICT}.
     *
     * @param roles the roles of the token the turn is sent with; the turn is answered with them only
     * @param authorizationVersion that token's authorization version
     */
    public Accepted send(UUID tenant, UUID identity, Set<Role> roles, long authorizationVersion, UUID conversationId,
                         String text, UUID clientMessageId) {
        requireProtector();
        String question = CopilotAnswerService.validQuestion(text, MESSAGE_SUFFIX);
        if (clientMessageId == null) {
            throw new BadRequestException("Invalid copilot message", "clientMessageId is required", MESSAGE_SUFFIX);
        }
        Optional<Accepted> replay = reads.execute(status -> {
            tenantSql.setTenant(tenant);
            owned(tenant, identity, conversationId);
            return conversations.findByClientMessageId(tenant, conversationId, clientMessageId)
                    .map(existing -> replay(existing, question));
        });
        if (replay.isPresent()) {
            return replay.get();
        }
        // Counted only for a new turn: a retry of one already sent is free.
        answers.checkRateLimit(identity);
        return writes.execute(status -> {
            tenantSql.setTenant(tenant);
            UUID membership = membership(tenant, identity);
            Conversation conversation = conversations.lockConversation(tenant, conversationId)
                    .filter(found -> found.membershipId().equals(membership))
                    .orElseThrow(CopilotConversationException::conversationNotFound);
            UUID id = UUID.randomUUID();
            List<String> roleNames = roles.stream().map(Role::name).sorted().toList();
            boolean inserted = conversations.insertTurn(tenant, id, conversation.id(),
                    conversations.nextSeq(tenant, conversation.id()),
                    protector.encrypt(CopilotTextProtector.Kind.MESSAGE, question), clientMessageId, roleNames,
                    authorizationVersion, settings.pendingGrace());
            if (!inserted) {
                // Sent at the same moment by another request: that one is the turn.
                return replay(conversations.findByClientMessageId(tenant, conversationId, clientMessageId)
                        .orElseThrow(), question);
            }
            conversations.touch(tenant, conversation.id(), settings.retention());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    worker.dispatch(tenant, id);
                }
            });
            return new Accepted(view(conversations.findMessage(tenant, conversation.id(), id).orElseThrow()), false);
        });
    }

    /** The caller's conversation; another member's, or another society's, is 404. */
    public ConversationView get(UUID tenant, UUID identity, UUID conversationId) {
        requireProtector();
        return reads.execute(status -> {
            tenantSql.setTenant(tenant);
            return view(owned(tenant, identity, conversationId));
        });
    }

    /** The conversation's messages after {@code after}, oldest first. */
    public MessagePage messages(UUID tenant, UUID identity, UUID conversationId, int after, int limit) {
        requireProtector();
        if (after < 0) {
            throw new BadRequestException("Validation failed", "after must be 0 or more", null);
        }
        return reads.execute(status -> {
            tenantSql.setTenant(tenant);
            owned(tenant, identity, conversationId);
            List<Message> rows = conversations.page(tenant, conversationId, after, limit);
            List<MessageView> items = new ArrayList<>();
            for (Message row : rows.subList(0, Math.min(limit, rows.size()))) {
                items.add(view(row));
            }
            return new MessagePage(items, rows.size() > limit ? items.getLast().seq() : null);
        });
    }

    /** The conversation, if the caller started it; otherwise 404, in this society or any other. */
    Conversation owned(UUID tenant, UUID identity, UUID conversationId) {
        UUID membership = membership(tenant, identity);
        return conversations.findConversation(tenant, conversationId)
                .filter(found -> found.membershipId().equals(membership))
                .orElseThrow(CopilotConversationException::conversationNotFound);
    }

    UUID membership(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(CopilotConversationException::noMembership);
    }

    void requireProtector() {
        if (!protector.isConfigured()) {
            throw CopilotConversationException.unavailable();
        }
    }

    private Accepted replay(Message existing, String question) {
        String sent = protector.decrypt(CopilotTextProtector.Kind.MESSAGE, existing.bodyEnc());
        if (!sent.equals(question)) {
            throw new IdempotentCommands.ConflictException();
        }
        return new Accepted(view(existing), true);
    }

    private ConversationView view(Conversation conversation) {
        return new ConversationView(conversation.id(), conversation.startedAt(), conversation.lastMessageAt(),
                conversation.deleteAfter());
    }

    private MessageView view(Message message) {
        String text = message.bodyEnc() == null ? null
                : protector.decrypt(CopilotTextProtector.Kind.MESSAGE, message.bodyEnc());
        return new MessageView(message.id(), message.seq(), message.author(), text, message.createdAt(),
                message.clientMessageId(), message.turnStatus(), message.replyTo(), message.answerStatus(),
                message.reason(), message.notice(), message.handoff(),
                message.citationsJson() == null ? null : json.readTree(message.citationsJson()),
                message.figuresJson() == null ? null : json.readTree(message.figuresJson()));
    }
}
