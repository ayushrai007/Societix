package com.societix.copilot.data;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Copilot conversations, their messages and ticket drafts (SOC-181 part 3). Every method runs in the
 * caller's transaction, which must already be bound to the society for RLS; every statement also filters
 * by the society. Text columns hold ciphertext only: this class never sees what a member typed.
 */
@Repository
public class ConversationRepository {

    private final JdbcTemplate jdbc;

    public ConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A conversation and its owner. */
    public record Conversation(UUID id, UUID membershipId, UUID identityId, Instant startedAt, Instant lastMessageAt,
                               Instant deleteAfter) {}

    /** One message. Text is ciphertext; {@code toString} leaves it out. */
    public record Message(UUID id, UUID conversationId, int seq, String author, byte[] bodyEnc, Instant createdAt,
                          UUID clientMessageId, String turnStatus, int attempts, List<String> submittedRoles,
                          Long authorizationVersion, UUID replyTo, String answerStatus, String reason, String handoff,
                          String notice, String citationsJson, String figuresJson) {

        @Override
        public String toString() {
            return "Message[id=" + id + ", seq=" + seq + ", author=" + author + ", turnStatus=" + turnStatus + "]";
        }
    }

    /** A turn a worker has claimed: everything needed to answer it. */
    public record ClaimedTurn(UUID id, UUID conversationId, UUID identityId, UUID membershipId, byte[] bodyEnc,
                              List<String> submittedRoles, long authorizationVersion, int attempt) {

        @Override
        public String toString() {
            return "ClaimedTurn[id=" + id + ", attempt=" + attempt + "]";
        }
    }

    /** A ticket draft. Title and description are ciphertext, present only while it is a draft. */
    public record Draft(UUID id, UUID conversationId, UUID messageId, UUID membershipId, String status, byte[] titleEnc,
                        byte[] descriptionEnc, String category, UUID ticketId, Instant createdAt, Instant decidedAt) {

        @Override
        public String toString() {
            return "Draft[id=" + id + ", status=" + status + ", category=" + category + "]";
        }
    }

    // ---- conversations ----

    public void insertConversation(UUID tenant, Conversation conversation) {
        jdbc.update("""
                INSERT INTO copilot_conversation (tenant_id, id, membership_id, identity_id, started_at, last_message_at,
                                                  delete_after)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, tenant, conversation.id(), conversation.membershipId(), conversation.identityId(),
                Timestamp.from(conversation.startedAt()), Timestamp.from(conversation.lastMessageAt()),
                Timestamp.from(conversation.deleteAfter()));
    }

    public Optional<Conversation> findConversation(UUID tenant, UUID id) {
        return jdbc.query("SELECT * FROM copilot_conversation WHERE tenant_id = ? AND id = ?",
                (row, number) -> conversation(row), tenant, id).stream().findFirst();
    }

    /** Locks the conversation so its next message number is taken by one writer at a time. */
    public Optional<Conversation> lockConversation(UUID tenant, UUID id) {
        return jdbc.query("SELECT * FROM copilot_conversation WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (row, number) -> conversation(row), tenant, id).stream().findFirst();
    }

    /** Records activity: the conversation is kept for {@code retention} from now. */
    public void touch(UUID tenant, UUID id, Duration retention) {
        jdbc.update("""
                UPDATE copilot_conversation
                SET last_message_at = greatest(last_message_at, clock_timestamp()),
                    delete_after = greatest(delete_after, clock_timestamp() + ?::interval)
                WHERE tenant_id = ? AND id = ?
                """, retention.toMillis() + " milliseconds", tenant, id);
    }

    // ---- messages ----

    public int nextSeq(UUID tenant, UUID conversationId) {
        Integer last = jdbc.queryForObject(
                "SELECT max(seq) FROM copilot_message WHERE tenant_id = ? AND conversation_id = ?",
                Integer.class, tenant, conversationId);
        return last == null ? 1 : last + 1;
    }

    /** Writes a member's turn; returns false when the conversation already has this client message id. */
    public boolean insertTurn(UUID tenant, UUID id, UUID conversationId, int seq, byte[] bodyEnc, UUID clientMessageId,
                              List<String> roles, long authorizationVersion, Duration pendingGrace) {
        return jdbc.update("""
                INSERT INTO copilot_message (tenant_id, id, conversation_id, seq, author, body_enc, client_message_id,
                                             turn_status, lease_until, submitted_roles, authorization_version)
                VALUES (?, ?, ?, ?, 'USER', ?, ?, 'PENDING', clock_timestamp() + ?::interval, ?, ?)
                ON CONFLICT (tenant_id, conversation_id, client_message_id) DO NOTHING
                """, tenant, id, conversationId, seq, bodyEnc, clientMessageId,
                pendingGrace.toMillis() + " milliseconds", roles.toArray(String[]::new), authorizationVersion) == 1;
    }

    public Optional<Message> findByClientMessageId(UUID tenant, UUID conversationId, UUID clientMessageId) {
        return jdbc.query("""
                SELECT * FROM copilot_message WHERE tenant_id = ? AND conversation_id = ? AND client_message_id = ?
                """, (row, number) -> message(row), tenant, conversationId, clientMessageId).stream().findFirst();
    }

    public Optional<Message> findMessage(UUID tenant, UUID conversationId, UUID id) {
        return jdbc.query("SELECT * FROM copilot_message WHERE tenant_id = ? AND conversation_id = ? AND id = ?",
                (row, number) -> message(row), tenant, conversationId, id).stream().findFirst();
    }

    /** Messages after {@code afterSeq}, oldest first, reading {@code limit + 1} to tell if more follow. */
    public List<Message> page(UUID tenant, UUID conversationId, int afterSeq, int limit) {
        return jdbc.query("""
                SELECT * FROM copilot_message WHERE tenant_id = ? AND conversation_id = ? AND seq > ?
                ORDER BY seq LIMIT ?
                """, (row, number) -> message(row), tenant, conversationId, afterSeq, limit + 1);
    }

    /**
     * Claims a turn for {@code lease}: a pending one, or one whose worker's lease ran out, while it has
     * tries left. Empty when it is done, held by another worker or out of tries.
     */
    public Optional<ClaimedTurn> claim(UUID tenant, UUID id, Duration lease, int maxAttempts) {
        return jdbc.query("""
                UPDATE copilot_message m
                SET turn_status = 'PROCESSING', attempts = attempts + 1, lease_until = clock_timestamp() + ?::interval
                FROM copilot_conversation c
                WHERE m.tenant_id = ? AND m.id = ? AND m.author = 'USER' AND m.attempts < ?
                  AND (m.turn_status = 'PENDING' OR (m.turn_status = 'PROCESSING' AND m.lease_until <= clock_timestamp()))
                  AND c.tenant_id = m.tenant_id AND c.id = m.conversation_id
                RETURNING m.id, m.conversation_id, c.identity_id, c.membership_id, m.body_enc, m.submitted_roles,
                          m.authorization_version, m.attempts
                """, (row, number) -> new ClaimedTurn(row.getObject("id", UUID.class),
                        row.getObject("conversation_id", UUID.class), row.getObject("identity_id", UUID.class),
                        row.getObject("membership_id", UUID.class), row.getBytes("body_enc"),
                        strings(row.getArray("submitted_roles")), row.getLong("authorization_version"),
                        row.getInt("attempts")),
                lease.toMillis() + " milliseconds", tenant, id, maxAttempts).stream().findFirst();
    }

    /** A turn whose tries are used up and which no worker holds: the sweep finishes it as unavailable. */
    public Optional<ClaimedTurn> claimExhausted(UUID tenant, UUID id, Duration lease, int maxAttempts) {
        return jdbc.query("""
                UPDATE copilot_message m
                SET turn_status = 'PROCESSING', lease_until = clock_timestamp() + ?::interval
                FROM copilot_conversation c
                WHERE m.tenant_id = ? AND m.id = ? AND m.author = 'USER' AND m.attempts >= ?
                  AND m.turn_status IN ('PENDING', 'PROCESSING') AND m.lease_until <= clock_timestamp()
                  AND c.tenant_id = m.tenant_id AND c.id = m.conversation_id
                RETURNING m.id, m.conversation_id, c.identity_id, c.membership_id, m.body_enc, m.submitted_roles,
                          m.authorization_version, m.attempts
                """, (row, number) -> new ClaimedTurn(row.getObject("id", UUID.class),
                        row.getObject("conversation_id", UUID.class), row.getObject("identity_id", UUID.class),
                        row.getObject("membership_id", UUID.class), row.getBytes("body_enc"),
                        strings(row.getArray("submitted_roles")), row.getLong("authorization_version"),
                        row.getInt("attempts")),
                lease.toMillis() + " milliseconds", tenant, id, maxAttempts).stream().findFirst();
    }

    /** Gives a claimed turn back to be tried again after {@code delay}; false if the claim was lost. */
    public boolean release(UUID tenant, ClaimedTurn turn, Duration delay) {
        return jdbc.update("""
                UPDATE copilot_message SET turn_status = 'PENDING', lease_until = clock_timestamp() + ?::interval
                WHERE tenant_id = ? AND id = ? AND turn_status = 'PROCESSING' AND attempts = ?
                """, delay.toMillis() + " milliseconds", tenant, turn.id(), turn.attempt()) == 1;
    }

    /**
     * Marks a claimed turn done, locking it first; false when the claim was lost to another worker (its
     * lease ran out and the turn was taken over), so the caller writes no reply.
     */
    public boolean finish(UUID tenant, ClaimedTurn turn) {
        return jdbc.update("""
                UPDATE copilot_message SET turn_status = 'DONE', lease_until = NULL
                WHERE tenant_id = ? AND id = ? AND turn_status = 'PROCESSING' AND attempts = ?
                """, tenant, turn.id(), turn.attempt()) == 1;
    }

    public void insertReply(UUID tenant, UUID id, UUID conversationId, int seq, UUID replyTo, byte[] bodyEnc,
                            String answerStatus, String reason, String handoff, String notice, String citationsJson,
                            String figuresJson) {
        jdbc.update("""
                INSERT INTO copilot_message (tenant_id, id, conversation_id, seq, author, body_enc, reply_to, answer_status,
                                             reason, handoff, notice, citations, figures)
                VALUES (?, ?, ?, ?, 'ASSISTANT', ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, tenant, id, conversationId, seq, bodyEnc, replyTo, answerStatus, reason, handoff, notice,
                citationsJson, figuresJson);
    }

    /** The current status and authorization version of a membership, if it is in this society. */
    public Optional<MembershipState> membershipState(UUID tenant, UUID membershipId) {
        return jdbc.query("""
                SELECT status, authorization_version FROM society_membership WHERE tenant_id = ? AND id = ?
                """, (row, number) -> new MembershipState(row.getString("status"), row.getLong("authorization_version")),
                tenant, membershipId).stream().findFirst();
    }

    public record MembershipState(String status, long authorizationVersion) {}

    // ---- ticket drafts ----

    public void insertDraft(UUID tenant, Draft draft) {
        jdbc.update("""
                INSERT INTO copilot_ticket_draft (tenant_id, id, conversation_id, message_id, membership_id, status,
                                                  title_enc, description_enc, category)
                VALUES (?, ?, ?, ?, ?, 'DRAFT', ?, ?, ?)
                """, tenant, draft.id(), draft.conversationId(), draft.messageId(), draft.membershipId(), draft.titleEnc(),
                draft.descriptionEnc(), draft.category());
    }

    /** The open or confirmed draft made from this question, if any. */
    public Optional<Draft> liveDraftFor(UUID tenant, UUID messageId) {
        return jdbc.query("""
                SELECT * FROM copilot_ticket_draft WHERE tenant_id = ? AND message_id = ? AND status IN ('DRAFT', 'CONFIRMED')
                """, (row, number) -> draft(row), tenant, messageId).stream().findFirst();
    }

    public Optional<Draft> findDraft(UUID tenant, UUID id) {
        return jdbc.query("SELECT * FROM copilot_ticket_draft WHERE tenant_id = ? AND id = ?",
                (row, number) -> draft(row), tenant, id).stream().findFirst();
    }

    public Optional<Draft> lockDraft(UUID tenant, UUID id) {
        return jdbc.query("SELECT * FROM copilot_ticket_draft WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (row, number) -> draft(row), tenant, id).stream().findFirst();
    }

    /** Confirms a draft: the ticket now holds the text, so the draft's copy is cleared. */
    public void confirmDraft(UUID tenant, UUID id, UUID ticketId) {
        jdbc.update("""
                UPDATE copilot_ticket_draft
                SET status = 'CONFIRMED', ticket_id = ?, title_enc = NULL, description_enc = NULL, decided_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND status = 'DRAFT'
                """, ticketId, tenant, id);
    }

    public void discardDraft(UUID tenant, UUID id) {
        jdbc.update("""
                UPDATE copilot_ticket_draft
                SET status = 'DISCARDED', title_enc = NULL, description_enc = NULL, decided_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND status = 'DRAFT'
                """, tenant, id);
    }

    // ---- retention ----

    /** Up to {@code limit} conversations of the society whose retention has ended, oldest first. */
    public List<UUID> dueForDeletion(UUID tenant, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM copilot_conversation WHERE tenant_id = ? AND delete_after <= clock_timestamp()
                ORDER BY delete_after, id LIMIT ?
                """, UUID.class, tenant, limit);
    }

    /**
     * Deletes a conversation whose retention has ended, with its messages and drafts; false when it is
     * gone or was used again since (a new message moves its retention on). The row is locked first, so a
     * message written meanwhile either sees it gone or keeps it.
     */
    public boolean deleteIfDue(UUID tenant, UUID id) {
        List<UUID> due = jdbc.queryForList("""
                SELECT id FROM copilot_conversation WHERE tenant_id = ? AND id = ? AND delete_after <= clock_timestamp()
                FOR UPDATE SKIP LOCKED
                """, UUID.class, tenant, id);
        if (due.isEmpty()) {
            return false;
        }
        jdbc.update("DELETE FROM copilot_ticket_draft WHERE tenant_id = ? AND conversation_id = ?", tenant, id);
        jdbc.update("DELETE FROM copilot_message WHERE tenant_id = ? AND conversation_id = ? AND author = 'ASSISTANT'",
                tenant, id);
        jdbc.update("DELETE FROM copilot_message WHERE tenant_id = ? AND conversation_id = ?", tenant, id);
        jdbc.update("DELETE FROM copilot_conversation WHERE tenant_id = ? AND id = ?", tenant, id);
        return true;
    }

    private static Conversation conversation(ResultSet row) throws SQLException {
        return new Conversation(row.getObject("id", UUID.class), row.getObject("membership_id", UUID.class),
                row.getObject("identity_id", UUID.class), instant(row, "started_at"), instant(row, "last_message_at"),
                instant(row, "delete_after"));
    }

    private static Message message(ResultSet row) throws SQLException {
        long version = row.getLong("authorization_version");
        Long authorizationVersion = row.wasNull() ? null : version;
        return new Message(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
                row.getInt("seq"), row.getString("author"), row.getBytes("body_enc"), instant(row, "created_at"),
                row.getObject("client_message_id", UUID.class), row.getString("turn_status"), row.getInt("attempts"),
                strings(row.getArray("submitted_roles")), authorizationVersion, row.getObject("reply_to", UUID.class),
                row.getString("answer_status"), row.getString("reason"), row.getString("handoff"),
                row.getString("notice"), row.getString("citations"), row.getString("figures"));
    }

    private static Draft draft(ResultSet row) throws SQLException {
        return new Draft(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
                row.getObject("message_id", UUID.class), row.getObject("membership_id", UUID.class),
                row.getString("status"), row.getBytes("title_enc"), row.getBytes("description_enc"),
                row.getString("category"), row.getObject("ticket_id", UUID.class), instant(row, "created_at"),
                instant(row, "decided_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return null;
        }
        try {
            return Arrays.stream((Object[]) array.getArray()).map(Object::toString).toList();
        } finally {
            array.free();
        }
    }
}
