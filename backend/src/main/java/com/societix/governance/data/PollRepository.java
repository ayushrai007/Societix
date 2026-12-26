package com.societix.governance.data;

import com.societix.governance.domain.Poll;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Polls, their responses, and who may respond (SOC-167). */
@Repository
public class PollRepository {

    private static final String COLUMNS = """
            id, tenant_id, question, options::text AS options, audience, one_response_per, opens_at, closes_at,
            results_visibility, status, created_by, closed_by, closed_at, idempotency_key, created_at, version
            """;

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final RowMapper<Poll> rowMapper = this::map;

    public PollRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    public boolean insert(Poll poll) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO poll(id, tenant_id, question, options, audience, one_response_per, opens_at,
                            closes_at, results_visibility, created_by, idempotency_key, created_at)
                        VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        poll.id(),
                        poll.tenantId(),
                        poll.question(),
                        jsonMapper.writeValueAsString(poll.options()),
                        poll.audience().name(),
                        poll.oneResponsePer().name(),
                        Timestamp.from(poll.opensAt()),
                        Timestamp.from(poll.closesAt()),
                        poll.resultsVisibility().name(),
                        poll.createdBy(),
                        poll.idempotencyKey(),
                        Timestamp.from(poll.createdAt()))
                == 1;
    }

    public Optional<Poll> find(UUID id) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM poll WHERE id = ?", rowMapper, id).stream().findFirst();
    }

    public Optional<Poll> findForUpdate(UUID id) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM poll WHERE id = ? FOR UPDATE", rowMapper, id)
                .stream().findFirst();
    }

    public Optional<Poll> findByIdempotencyKey(String key) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM poll WHERE idempotency_key = ?", rowMapper, key)
                .stream().findFirst();
    }

    public List<Poll> page(int offset, int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM poll ORDER BY created_at DESC, id OFFSET ? LIMIT ?", rowMapper, offset, limit);
    }

    /** Closes the poll now; its scheduled closes_at is kept and closed_at records when it closed. */
    public void close(UUID id, UUID closedBy, Instant closedAt) {
        jdbcTemplate.update("UPDATE poll SET status = 'CLOSED', closed_by = ?, closed_at = ? "
                + "WHERE id = ? AND status = 'OPEN'", closedBy, Timestamp.from(closedAt), id);
    }

    // Respondents ------------------------------------------------------------------------------------

    /** The user's approved membership in the request's society. */
    public Optional<UUID> approvedMembership(UUID identityId) {
        return jdbcTemplate.queryForList(
                        "SELECT id FROM society_membership WHERE identity_id = ? AND status = 'APPROVED'", UUID.class,
                        identityId)
                .stream()
                .findFirst();
    }

    /** True when the membership owns the unit (or any unit, when {@code unitId} is null) on the day. */
    public boolean owns(UUID membershipId, UUID unitId, LocalDate day) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM unit_ownership WHERE membership_id = ? AND (?::uuid IS NULL OR unit_id = ?::uuid)
                               AND starts_on <= ? AND (ends_on IS NULL OR ends_on >= ?))
                """,
                Boolean.class,
                membershipId,
                unitId,
                unitId,
                day,
                day));
    }

    /** True when the membership lives in the unit (or any unit) now. Caretakers are not residents. */
    public boolean resides(UUID membershipId, UUID unitId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM unit_occupancy WHERE membership_id = ? AND (?::uuid IS NULL OR unit_id = ?::uuid)
                               AND ended_at IS NULL AND relationship IN ('OWNER_RESIDENT', 'TENANT', 'FAMILY'))
                """,
                Boolean.class,
                membershipId,
                unitId,
                unitId));
    }

    // Responses --------------------------------------------------------------------------------------

    /** False when the respondent key has already answered. */
    public boolean respond(UUID tenantId, UUID pollId, String respondentKey, int option, UUID membershipId,
            UUID unitId, Instant at) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO poll_response(tenant_id, poll_id, respondent_key, option_index, membership_id,
                            unit_id, responded_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, poll_id, respondent_key) DO NOTHING
                        """,
                        tenantId,
                        pollId,
                        respondentKey,
                        option,
                        membershipId,
                        unitId,
                        Timestamp.from(at))
                == 1;
    }

    /** The option this respondent key chose, and when, if it has answered. */
    public Optional<Mine> response(UUID pollId, String respondentKey) {
        return jdbcTemplate.query(
                        "SELECT option_index, responded_at FROM poll_response WHERE poll_id = ? AND respondent_key = ?",
                        (row, number) -> new Mine(row.getInt(1), row.getTimestamp(2).toInstant()),
                        pollId,
                        respondentKey)
                .stream()
                .findFirst();
    }

    public record Mine(int option, Instant respondedAt) {}

    /** The number of responses for each option, in option order. */
    public long[] counts(UUID pollId, int options) {
        long[] counts = new long[options];
        jdbcTemplate.query(
                "SELECT option_index, count(*) FROM poll_response WHERE poll_id = ? GROUP BY option_index",
                (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                    int index = row.getInt(1);
                    if (index < options) {
                        counts[index] = row.getLong(2);
                    }
                },
                pollId);
        return counts;
    }

    private Poll map(ResultSet result, int rowNumber) throws SQLException {
        List<String> options = new ArrayList<>();
        JsonNode array = jsonMapper.readTree(result.getString("options"));
        array.forEach(option -> options.add(option.asText()));
        return new Poll(
                result.getObject("id", UUID.class),
                result.getObject("tenant_id", UUID.class),
                result.getString("question"),
                List.copyOf(options),
                Poll.Audience.valueOf(result.getString("audience")),
                Poll.RespondentUnit.valueOf(result.getString("one_response_per")),
                result.getTimestamp("opens_at").toInstant(),
                result.getTimestamp("closes_at").toInstant(),
                Poll.ResultsVisibility.valueOf(result.getString("results_visibility")),
                Poll.Status.valueOf(result.getString("status")),
                result.getObject("created_by", UUID.class),
                result.getObject("closed_by", UUID.class),
                result.getTimestamp("closed_at") == null ? null : result.getTimestamp("closed_at").toInstant(),
                result.getString("idempotency_key"),
                result.getTimestamp("created_at").toInstant(),
                result.getLong("version"));
    }
}
