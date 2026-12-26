package com.societix.copilot.internal;

import com.societix.copilot.data.ConversationRepository;
import com.societix.copilot.data.ConversationRepository.ClaimedTurn;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers conversation turns (SOC-181 part 3, AI-02). A turn is sent with {@code 202}; once its
 * transaction commits it is handed here, and the sweep ({@link CopilotTurnSweeper}) hands over any turn
 * whose hand-off was lost. Each turn is answered by the same engine as {@code POST /api/v1/copilot/answers}
 * ({@link CopilotAnswerService#answerTurn}), so it is masked, checked, audited and bounded by the same
 * deadline. The engine's stages run in their own transactions; no transaction is held open across them.
 *
 * <ol>
 *   <li>The turn is claimed for a lease: a pending turn, or one whose worker's lease ran out, while it has
 *       tries left. Two workers never answer the same turn: the reply is written only by the claim that
 *       still holds it.
 *   <li>The turn is answered with the roles of the token it was sent with, and only while the membership
 *       is still approved with that token's authorization version. A role change in between (a downgrade,
 *       a suspension) ends the turn with {@code ACCESS_CHANGED} and nothing read; the member asks again with
 *       their new token, and that answer is narrowed at once.
 *   <li>An access-log row that cannot be written in time, or any other failure, gives the turn back to be
 *       tried again; after the last try it is answered as unavailable, with nothing read.
 * </ol>
 *
 * <p>The reply stores what the member is shown: the answer with their own words put back, encrypted, and
 * the citations and figures. The masked question is never stored. Nothing about the text is logged.
 */
@Component
public class CopilotTurnWorker {

    private static final Logger logger = LoggerFactory.getLogger(CopilotTurnWorker.class);

    /** Reasons a turn ends without the engine's answer. Fixed names, like the engine's own reasons. */
    static final String ACCESS_CHANGED = "ACCESS_CHANGED";
    static final String AUDIT_UNAVAILABLE = "AUDIT_UNAVAILABLE";
    static final String UNAVAILABLE = "UNAVAILABLE";

    /** How soon a turn given back after an unexpected failure is tried again. */
    static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    private final ConversationRepository conversations;
    private final CopilotAnswerService answers;
    private final CopilotTextProtector protector;
    private final ConversationProperties settings;
    private final TenantSql tenantSql;
    private final TransactionTemplate writes;
    private final JsonMapper json;
    private final CopilotTurnExecutor executor;
    private final Semaphore permits;

    CopilotTurnWorker(ConversationRepository conversations, CopilotAnswerService answers, CopilotTextProtector protector,
                      ConversationProperties settings, TenantSql tenantSql, PlatformTransactionManager transactions,
                      JsonMapper json, CopilotTurnExecutor executor) {
        this.conversations = conversations;
        this.answers = answers;
        this.protector = protector;
        this.settings = settings;
        this.tenantSql = tenantSql;
        this.writes = new TransactionTemplate(transactions);
        this.json = json;
        this.executor = executor;
        this.permits = new Semaphore(settings.maxConcurrentTurns());
    }

    /**
     * Hands a turn to the executor, if this instance has room for it; otherwise it stays pending and the
     * sweep picks it up after {@code pending-grace}.
     */
    public void dispatch(UUID tenant, UUID messageId) {
        if (!permits.tryAcquire()) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    process(tenant, messageId);
                } catch (RuntimeException failed) {
                    logger.atWarn().addKeyValue("societyId", tenant).addKeyValue("messageId", messageId)
                            .addKeyValue("failureType", failed.getClass().getSimpleName())
                            .log("Copilot turn could not be answered; the sweep will try again");
                } finally {
                    permits.release();
                }
            });
        } catch (RejectedExecutionException rejected) {
            permits.release();
        }
    }

    /** Answers one turn if it can be claimed; a turn already answered, or held by another worker, is left. */
    public void process(UUID tenant, UUID messageId) {
        Optional<ClaimedTurn> claimed = writes.execute(status -> {
            tenantSql.setTenant(tenant);
            return conversations.claim(tenant, messageId, settings.processingLease(), settings.maxAttempts());
        });
        if (claimed.isEmpty()) {
            // A turn out of tries that nobody holds is finished as unavailable.
            writes.execute(status -> {
                tenantSql.setTenant(tenant);
                return conversations.claimExhausted(tenant, messageId, settings.processingLease(), settings.maxAttempts());
            }).ifPresent(turn -> reply(tenant, turn, Reply.unavailable(UNAVAILABLE)));
            return;
        }
        ClaimedTurn turn = claimed.get();
        if (!stillAuthorized(tenant, turn)) {
            reply(tenant, turn, Reply.unavailable(ACCESS_CHANGED));
            return;
        }
        CopilotAnswerService.Answer answer;
        try {
            String question = protector.decrypt(CopilotTextProtector.Kind.MESSAGE, turn.bodyEnc());
            answer = answers.answerTurn(tenant, turn.identityId(), roles(turn.submittedRoles()), question, turn.id());
        } catch (CopilotAnswerService.AuditUnavailableException late) {
            retryOrGiveUp(tenant, turn, CopilotAnswerService.AuditUnavailableException.RETRY_AFTER, AUDIT_UNAVAILABLE);
            return;
        } catch (RuntimeException failed) {
            logger.atWarn().addKeyValue("societyId", tenant).addKeyValue("messageId", turn.id())
                    .addKeyValue("attempt", turn.attempt()).addKeyValue("failureType", failed.getClass().getSimpleName())
                    .log("Copilot turn failed");
            retryOrGiveUp(tenant, turn, RETRY_DELAY, UNAVAILABLE);
            return;
        }
        reply(tenant, turn, Reply.of(answer));
    }

    private void retryOrGiveUp(UUID tenant, ClaimedTurn turn, Duration delay, String reason) {
        if (turn.attempt() >= settings.maxAttempts()) {
            reply(tenant, turn, Reply.unavailable(reason));
            return;
        }
        writes.executeWithoutResult(status -> {
            tenantSql.setTenant(tenant);
            conversations.release(tenant, turn, delay);
        });
    }

    /** Whether the membership is still approved with the authorization version the turn was sent with. */
    private boolean stillAuthorized(UUID tenant, ClaimedTurn turn) {
        return writes.execute(status -> {
            tenantSql.setTenant(tenant);
            return conversations.membershipState(tenant, turn.membershipId())
                    .filter(state -> "APPROVED".equals(state.status())
                            && state.authorizationVersion() == turn.authorizationVersion())
                    .isPresent();
        });
    }

    /** Writes the reply and marks the turn done, only while this worker's claim still holds the turn. */
    private void reply(UUID tenant, ClaimedTurn turn, Reply reply) {
        writes.executeWithoutResult(status -> {
            tenantSql.setTenant(tenant);
            if (conversations.lockConversation(tenant, turn.conversationId()).isEmpty()
                    || !conversations.finish(tenant, turn)) {
                return;
            }
            conversations.insertReply(tenant, UUID.randomUUID(), turn.conversationId(),
                    conversations.nextSeq(tenant, turn.conversationId()), turn.id(),
                    reply.text() == null ? null : protector.encrypt(CopilotTextProtector.Kind.MESSAGE, reply.text()),
                    reply.status(), reply.reason(), reply.handoff(), reply.notice(),
                    json.writeValueAsString(reply.citations()),
                    reply.figures() == null ? null : json.writeValueAsString(reply.figures()));
            conversations.touch(tenant, turn.conversationId(), settings.retention());
        });
    }

    private static Set<Role> roles(List<String> names) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (String name : names) {
            Role.fromClaim(name).ifPresent(roles::add);
        }
        return roles;
    }

    /** What the member is shown for a turn. */
    record Reply(String status, String text, String reason, String handoff, String notice,
                 List<CopilotAnswerService.Citation> citations, CopilotAnswerService.Figures figures) {

        static Reply of(CopilotAnswerService.Answer answer) {
            return new Reply(answer.status().name(), answer.answer(),
                    answer.reason() == null ? null : answer.reason().name(), answer.handoff(), answer.message(),
                    answer.citations(), answer.figures());
        }

        static Reply unavailable(String reason) {
            String notice = switch (reason) {
                case ACCESS_CHANGED -> "Your access changed before this question was answered. Please ask again.";
                case AUDIT_UNAVAILABLE -> "The question could not be recorded in time, so it was not answered. Please try again.";
                default -> "The assistant is unavailable right now. Please try again later.";
            };
            return new Reply(CopilotAnswerService.Status.FALLBACK.name(), null, reason, null, notice, List.of(), null);
        }

        @Override
        public String toString() {
            return "Reply[status=" + status + ", reason=" + reason + "]";
        }
    }
}
