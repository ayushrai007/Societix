package com.societix.governance.data;

import com.societix.governance.domain.BallotCrypto;
import com.societix.governance.domain.BallotRejection;
import com.societix.governance.domain.PassRule;
import com.societix.governance.domain.Resolution;
import com.societix.governance.domain.ResolutionSpending;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolutions, who voted, the ballot box and tallies (SOC-162). Callers run in a tenant-bound transaction.
 *
 * <p>The runtime role may write the ballot box but not read it: ballots are read only through
 * {@code governance_published_ballots} (a closed resolution's ballots) and {@code governance_ballot_receipt}
 * (one ballot by its commitment). No query here joins a participation to a ballot, and none can.
 */
@Repository
public class ResolutionRepository {

    private static final String COLUMNS = """
            id, tenant_id, meeting_id, title, body, options::text AS options, opens_at, closes_at, status, created_by,
            created_at, idempotency_key, closed_at, closed_by, version, pass_rule, pass_base, pass_numerator,
            pass_denominator, quorum_required, spend_minor
            """;

    /** A line of the frozen roll the caller may vote for. */
    public record RollLine(UUID entryId, UUID unitId, String unitLabel, int weight) {}

    /** A roll line of the caller's, and whether and when it voted. */
    public record MyLine(UUID unitId, String unitLabel, int weight, Instant castAt) {}

    /** Who voted: never what. */
    public record Participation(UUID id, UUID membershipId, UUID unitId, String unitLabel, int weight, Instant castAt) {}

    /**
     * The stored tally, with the audit entry that pins it. {@code outcome} is the frozen pass rule and quorum
     * applied to the totals.
     */
    public record Tally(UUID resolutionId, int rollWeight, int ballotCount, int ballotWeight, int participationCount,
                        int participationWeight, int[] optionWeights, int[] optionBallots, byte[] merkleRoot,
                        byte[] tallyDigest, UUID auditOperationId, Instant talliedAt, UUID talliedBy,
                        PassRule.Outcome outcome) {}

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final RowMapper<Resolution> resolutionMapper = this::map;

    public ResolutionRepository(JdbcTemplate jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Serializes casts and the close of one resolution for the rest of the caller's transaction, so two
     * casts for the same roll line give one ballot and no cast commits after the close. The key is scoped
     * by society, so societies never wait on each other.
     */
    public void lock(UUID tenantId, UUID resolutionId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", String.class,
                "societix.resolution:" + tenantId + ":" + resolutionId);
    }

    public boolean insert(Resolution resolution) {
        PassRule rule = resolution.passRule();
        return jdbc.update("""
                INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, closes_at,
                    created_by, created_at, idempotency_key, pass_rule, pass_base, pass_numerator, pass_denominator,
                    quorum_required, spend_minor)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                """,
                resolution.id(), resolution.tenantId(), resolution.meetingId(), resolution.title(), resolution.body(),
                jsonMapper.writeValueAsString(resolution.options()), Timestamp.from(resolution.opensAt()),
                Timestamp.from(resolution.closesAt()), resolution.createdBy(), Timestamp.from(resolution.createdAt()),
                resolution.idempotencyKey(), rule.type().name(), rule.base().name(), rule.numerator(),
                rule.denominator(), resolution.quorumRequired(), resolution.spendMinor()) == 1;
    }

    /**
     * Writes a capex resolution's lines in one statement; the database copies each fund's code and name and
     * reads its balance and the time from the ledger (V68), and refuses a line the balance does not cover.
     */
    public List<ResolutionSpending.Line> insertSpending(UUID tenantId, UUID resolutionId, List<Long> accountIds,
                                                       List<Long> amounts) {
        return jdbc.query("""
                INSERT INTO governance_resolution_spend (tenant_id, resolution_id, ledger_account_id, amount_minor)
                SELECT ?, ?, line.account_id, line.amount_minor
                FROM unnest(?::bigint[], ?::bigint[]) AS line (account_id, amount_minor)
                RETURNING ledger_account_id, account_code, account_name, amount_minor, balance_at_opening_minor,
                    balance_as_of
                """, statement -> {
                    statement.setObject(1, tenantId);
                    statement.setObject(2, resolutionId);
                    statement.setArray(3, statement.getConnection().createArrayOf("bigint", accountIds.toArray()));
                    statement.setArray(4, statement.getConnection().createArrayOf("bigint", amounts.toArray()));
                }, (rs, row) -> spendingLine(rs));
    }

    /** A capex resolution's frozen lines, empty for one that spends nothing. */
    public List<ResolutionSpending.Line> spending(UUID tenantId, UUID resolutionId) {
        return jdbc.query("""
                SELECT ledger_account_id, account_code, account_name, amount_minor, balance_at_opening_minor,
                    balance_as_of
                FROM governance_resolution_spend WHERE tenant_id = ? AND resolution_id = ?
                ORDER BY ledger_account_id
                """, (rs, row) -> spendingLine(rs), tenantId, resolutionId);
    }

    public Optional<Long> spendingAuditPosition(UUID tenantId, UUID resolutionId, UUID operationId) {
        return jdbc.queryForList("""
                SELECT chain_position FROM audit_log
                WHERE tenant_id = ? AND action = 'RESOLUTION_SPENDING_FROZEN' AND operation_id = ?
                  AND resource_type = 'governance_resolution' AND resource_id = ?
                """, Long.class, tenantId, operationId, resolutionId).stream().findFirst();
    }

    private static ResolutionSpending.Line spendingLine(ResultSet rs) throws SQLException {
        return new ResolutionSpending.Line(rs.getLong("ledger_account_id"), rs.getString("account_code"),
                rs.getString("account_name"), rs.getLong("amount_minor"), rs.getLong("balance_at_opening_minor"),
                rs.getTimestamp("balance_as_of").toInstant());
    }

    public Optional<Resolution> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM governance_resolution WHERE tenant_id = ? AND id = ?",
                resolutionMapper, tenantId, id).stream().findFirst();
    }

    public Optional<Resolution> findByIdempotencyKey(UUID tenantId, String key) {
        return jdbc.query("SELECT " + COLUMNS + " FROM governance_resolution WHERE tenant_id = ? AND idempotency_key = ?",
                resolutionMapper, tenantId, key).stream().findFirst();
    }

    /** A meeting's resolutions in the order they were put, after the given key. */
    public List<Resolution> byMeeting(UUID tenantId, UUID meetingId, Instant afterCreatedAt, UUID afterId, int limit) {
        List<Object> arguments = new ArrayList<>(List.of(tenantId, meetingId));
        String after = "";
        if (afterCreatedAt != null) {
            after = " AND (created_at, id) > (?, ?)";
            arguments.add(Timestamp.from(afterCreatedAt));
            arguments.add(afterId);
        }
        arguments.add(limit);
        return jdbc.query("SELECT " + COLUMNS + " FROM governance_resolution WHERE tenant_id = ? AND meeting_id = ?"
                + after + " ORDER BY created_at, id LIMIT ?", resolutionMapper, arguments.toArray());
    }

    public void close(UUID tenantId, UUID id, UUID actor, Instant at) {
        jdbc.update("""
                UPDATE governance_resolution SET status = 'CLOSED', closed_at = ?, closed_by = ?
                WHERE tenant_id = ? AND id = ? AND status = 'OPEN'
                """, Timestamp.from(at), actor, tenantId, id);
    }

    /** The lines of the meeting's frozen roll that the membership casts. */
    public List<RollLine> rollLines(UUID tenantId, UUID meetingId, UUID membershipId) {
        return jdbc.query("""
                SELECT e.id, e.unit_id, su.unit_label, e.weight
                FROM governance_voter_roll_entry e
                LEFT JOIN society_unit su ON su.tenant_id = e.tenant_id AND su.id = e.unit_id
                WHERE e.tenant_id = ? AND e.meeting_id = ? AND e.membership_id = ?
                ORDER BY su.unit_label NULLS FIRST, e.id
                """, (rs, row) -> new RollLine(rs.getObject("id", UUID.class), rs.getObject("unit_id", UUID.class),
                        rs.getString("unit_label"), rs.getInt("weight")),
                tenantId, meetingId, membershipId);
    }

    public boolean participated(UUID tenantId, UUID resolutionId, UUID rollEntryId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM governance_ballot_participation
                               WHERE tenant_id = ? AND resolution_id = ? AND roll_entry_id = ?)
                """, Boolean.class, tenantId, resolutionId, rollEntryId));
    }

    /** SQLSTATE the participation and ballot guards raise when the voting window has ended by the database's clock. */
    public static final String VOTING_CLOSED_SQLSTATE = "23V01";
    /** SQLSTATE the participation guard raises when the voter's membership is no longer approved. */
    public static final String NOT_APPROVED_SQLSTATE = "23V02";

    /**
     * The refusal a participation or ballot insert was stopped for by the database, read from the
     * SQLSTATE its guard raised, or empty for any other failure. The guards check the window on the
     * database's own clock, so a window that ends between the service's check and the insert lands here.
     */
    public static Optional<BallotRejection.Reason> refusal(DataAccessException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                return switch (sql.getSQLState()) {
                    case VOTING_CLOSED_SQLSTATE -> Optional.of(BallotRejection.Reason.VOTING_NOT_OPEN);
                    case NOT_APPROVED_SQLSTATE -> Optional.of(BallotRejection.Reason.NOT_A_MEMBER);
                    default -> Optional.empty();
                };
            }
        }
        return Optional.empty();
    }

    /** Records who voted; the database sets and returns the time. */
    public Instant insertParticipation(UUID tenantId, UUID id, UUID resolutionId, UUID membershipId, RollLine line) {
        return jdbc.queryForObject("""
                INSERT INTO governance_ballot_participation (id, tenant_id, resolution_id, roll_entry_id, membership_id,
                    unit_id, weight, cast_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, clock_timestamp())
                RETURNING cast_at
                """, (rs, row) -> rs.getTimestamp("cast_at").toInstant(),
                id, tenantId, resolutionId, line.entryId(), membershipId, line.unitId(), line.weight());
    }

    /** Drops what was voted into the box. No column of it names the voter. */
    public void insertBallot(UUID tenantId, UUID resolutionId, byte[] commitment, int option, int weight, byte[] nonce) {
        jdbc.update("""
                INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                VALUES (?, ?, ?, ?, ?, ?)
                """, tenantId, resolutionId, commitment, option, weight, nonce);
    }

    public List<MyLine> myLines(UUID tenantId, UUID resolutionId, UUID meetingId, UUID membershipId) {
        return jdbc.query("""
                SELECT e.unit_id, su.unit_label, e.weight, p.cast_at
                FROM governance_voter_roll_entry e
                LEFT JOIN society_unit su ON su.tenant_id = e.tenant_id AND su.id = e.unit_id
                LEFT JOIN governance_ballot_participation p
                    ON p.tenant_id = e.tenant_id AND p.resolution_id = ? AND p.roll_entry_id = e.id
                WHERE e.tenant_id = ? AND e.meeting_id = ? AND e.membership_id = ?
                ORDER BY su.unit_label NULLS FIRST, e.id
                """, (rs, row) -> new MyLine(rs.getObject("unit_id", UUID.class), rs.getString("unit_label"),
                        rs.getInt("weight"), instant(rs, "cast_at")),
                resolutionId, tenantId, meetingId, membershipId);
    }

    /** Who voted, in the order they voted, after the given key. */
    public List<Participation> participations(UUID tenantId, UUID resolutionId, Instant afterCastAt, UUID afterId, int limit) {
        List<Object> arguments = new ArrayList<>(List.of(tenantId, resolutionId));
        String after = "";
        if (afterCastAt != null) {
            after = " AND (p.cast_at, p.id) > (?, ?)";
            arguments.add(Timestamp.from(afterCastAt));
            arguments.add(afterId);
        }
        arguments.add(limit);
        return jdbc.query("""
                SELECT p.id, p.membership_id, p.unit_id, su.unit_label, p.weight, p.cast_at
                FROM governance_ballot_participation p
                LEFT JOIN society_unit su ON su.tenant_id = p.tenant_id AND su.id = p.unit_id
                WHERE p.tenant_id = ? AND p.resolution_id = ?""" + after + """

                ORDER BY p.cast_at, p.id
                LIMIT ?
                """, (rs, row) -> new Participation(rs.getObject("id", UUID.class),
                        rs.getObject("membership_id", UUID.class), rs.getObject("unit_id", UUID.class),
                        rs.getString("unit_label"), rs.getInt("weight"), instant(rs, "cast_at")),
                arguments.toArray());
    }

    /** The number and total weight of participations. */
    public int[] participationTotals(UUID tenantId, UUID resolutionId) {
        return jdbc.queryForObject("""
                SELECT count(*)::integer AS voters, COALESCE(sum(weight), 0)::integer AS weight
                FROM governance_ballot_participation WHERE tenant_id = ? AND resolution_id = ?
                """, (rs, row) -> new int[] {rs.getInt("voters"), rs.getInt("weight")}, tenantId, resolutionId);
    }

    public int rollWeight(UUID tenantId, UUID meetingId) {
        Integer weight = jdbc.queryForObject("""
                SELECT COALESCE(sum(weight), 0)::integer FROM governance_voter_roll_entry WHERE tenant_id = ? AND meeting_id = ?
                """, Integer.class, tenantId, meetingId);
        return weight == null ? 0 : weight;
    }

    public int rollLineCount(UUID tenantId, UUID meetingId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*)::integer FROM governance_voter_roll_entry WHERE tenant_id = ? AND meeting_id = ?",
                Integer.class, tenantId, meetingId);
        return count == null ? 0 : count;
    }

    /** A closed resolution's ballots in commitment order; nothing while it is open. {@code limit} null reads all. */
    public List<BallotCrypto.Ballot> publishedBallots(UUID resolutionId, byte[] afterCommitment, Integer limit) {
        return jdbc.query("""
                SELECT commitment, option_index, weight, nonce FROM governance_published_ballots(?, ?, ?)
                """, (rs, row) -> new BallotCrypto.Ballot(rs.getBytes("commitment"), rs.getInt("option_index"),
                        rs.getInt("weight"), rs.getBytes("nonce")),
                resolutionId, afterCommitment, limit);
    }

    /** One ballot's option and weight by its commitment. */
    public Optional<int[]> receipt(UUID resolutionId, byte[] commitment) {
        return jdbc.query("SELECT option_index, weight FROM governance_ballot_receipt(?, ?)",
                (rs, row) -> new int[] {rs.getInt("option_index"), rs.getInt("weight")}, resolutionId, commitment)
                .stream().findFirst();
    }

    public void insertTally(UUID tenantId, Tally tally) {
        jdbc.update("""
                INSERT INTO governance_resolution_tally (tenant_id, resolution_id, roll_weight, ballot_count, ballot_weight,
                    participation_count, participation_weight, option_weights, option_ballots, merkle_root, tally_digest,
                    audit_operation_id, tallied_at, tallied_by, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?)
                """, tenantId, tally.resolutionId(), tally.rollWeight(), tally.ballotCount(), tally.ballotWeight(),
                tally.participationCount(), tally.participationWeight(),
                jsonMapper.writeValueAsString(tally.optionWeights()), jsonMapper.writeValueAsString(tally.optionBallots()),
                tally.merkleRoot(), tally.tallyDigest(), tally.auditOperationId(), Timestamp.from(tally.talliedAt()),
                tally.talliedBy(), tally.outcome().name());
    }

    public Optional<Tally> tally(UUID tenantId, UUID resolutionId) {
        return jdbc.query("""
                SELECT resolution_id, roll_weight, ballot_count, ballot_weight, participation_count, participation_weight,
                       option_weights::text AS option_weights, option_ballots::text AS option_ballots, merkle_root,
                       tally_digest, audit_operation_id, tallied_at, tallied_by, outcome
                FROM governance_resolution_tally WHERE tenant_id = ? AND resolution_id = ?
                """, (rs, row) -> new Tally(rs.getObject("resolution_id", UUID.class), rs.getInt("roll_weight"),
                        rs.getInt("ballot_count"), rs.getInt("ballot_weight"), rs.getInt("participation_count"),
                        rs.getInt("participation_weight"), ints(rs.getString("option_weights")),
                        ints(rs.getString("option_ballots")), rs.getBytes("merkle_root"), rs.getBytes("tally_digest"),
                        rs.getObject("audit_operation_id", UUID.class), instant(rs, "tallied_at"),
                        rs.getObject("tallied_by", UUID.class),
                        PassRule.Outcome.valueOf(rs.getString("outcome"))),
                tenantId, resolutionId).stream().findFirst();
    }

    /** The chain position of the audit entry that pins a tally, if it is there and names the resolution. */
    public Optional<Long> tallyAuditPosition(UUID tenantId, UUID resolutionId, UUID operationId) {
        return jdbc.queryForList("""
                SELECT chain_position FROM audit_log
                WHERE tenant_id = ? AND action = 'RESOLUTION_TALLIED' AND operation_id = ?
                  AND resource_type = 'governance_resolution' AND resource_id = ?
                """, Long.class, tenantId, operationId, resolutionId).stream().findFirst();
    }

    public void insertRejection(UUID tenantId, BallotRejection rejection) {
        jdbc.update("""
                INSERT INTO governance_ballot_rejection (id, tenant_id, resolution_id, identity_id, membership_id,
                    requested_unit_id, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, rejection.id(), tenantId, rejection.resolutionId(), rejection.identityId(), rejection.membershipId(),
                rejection.requestedUnitId(), rejection.reason().name());
    }

    public List<BallotRejection> rejections(UUID tenantId, UUID resolutionId, Instant afterAt, UUID afterId, int limit) {
        List<Object> arguments = new ArrayList<>(List.of(tenantId, resolutionId));
        String after = "";
        if (afterAt != null) {
            after = " AND (attempted_at, id) > (?, ?)";
            arguments.add(Timestamp.from(afterAt));
            arguments.add(afterId);
        }
        arguments.add(limit);
        return jdbc.query("""
                SELECT id, resolution_id, identity_id, membership_id, requested_unit_id, reason, attempted_at
                FROM governance_ballot_rejection WHERE tenant_id = ? AND resolution_id = ?""" + after + """

                ORDER BY attempted_at, id
                LIMIT ?
                """, (rs, row) -> new BallotRejection(rs.getObject("id", UUID.class),
                        rs.getObject("resolution_id", UUID.class), rs.getObject("identity_id", UUID.class),
                        rs.getObject("membership_id", UUID.class), rs.getObject("requested_unit_id", UUID.class),
                        BallotRejection.Reason.valueOf(rs.getString("reason")), instant(rs, "attempted_at")),
                arguments.toArray());
    }

    private Resolution map(ResultSet rs, int row) throws SQLException {
        JsonNode options = jsonMapper.readTree(rs.getString("options"));
        List<String> labels = new ArrayList<>();
        options.forEach(option -> labels.add(option.stringValue()));
        return new Resolution(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("meeting_id", UUID.class),
                rs.getString("title"),
                rs.getString("body"),
                labels,
                instant(rs, "opens_at"),
                instant(rs, "closes_at"),
                Resolution.Status.valueOf(rs.getString("status")),
                rs.getObject("created_by", UUID.class),
                instant(rs, "created_at"),
                rs.getString("idempotency_key"),
                instant(rs, "closed_at"),
                rs.getObject("closed_by", UUID.class),
                rs.getLong("version"),
                passRule(rs),
                rs.getInt("quorum_required"),
                rs.getObject("spend_minor", Long.class));
    }

    private static PassRule passRule(ResultSet rs) throws SQLException {
        return new PassRule(PassRule.Type.valueOf(rs.getString("pass_rule")), PassRule.Base.valueOf(rs.getString("pass_base")),
                rs.getObject("pass_numerator", Integer.class), rs.getObject("pass_denominator", Integer.class));
    }

    private int[] ints(String json) {
        JsonNode node = jsonMapper.readTree(json);
        int[] values = new int[node.size()];
        for (int index = 0; index < values.length; index++) {
            values[index] = node.get(index).intValue();
        }
        return values;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
