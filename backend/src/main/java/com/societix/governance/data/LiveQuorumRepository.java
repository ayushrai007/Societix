package com.societix.governance.data;

import com.societix.governance.domain.MeetingVoting;
import com.societix.governance.domain.QuorumRule;
import com.societix.governance.domain.VoteWeighting;
import com.societix.governance.domain.VoterPool;
import com.societix.governance.domain.VoterRoll;
import com.societix.governance.domain.VoterRollEntry;
import com.societix.governance.domain.VotingPolicy;
import java.sql.Date;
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
import org.springframework.stereotype.Repository;

/** Vote weighting, meeting voter pools, frozen voter rolls and attendance (SOC-161). Callers run in a tenant-bound transaction. */
@Repository
public class LiveQuorumRepository {

    /** A member who casts a vote, and the flat it is for; {@code unitId} is null for a vote per person. */
    public record Voter(UUID membershipId, UUID unitId) {}

    /**
     * Verified ownership in effect on the record date, of approved resident members, each with the start
     * and record time of the owner's unbroken ownership of that flat. A share split (SOC-17) ends the
     * current rows and inserts new ones that start where they ended, so the chain is walked back through
     * those rows: a split never changes who was recorded first, and so never changes who casts the vote.
     */
    private static final String OWNERS = """
            owners_now AS (
                SELECT o.tenant_id, o.unit_id, o.membership_id, o.starts_on, o.created_at, o.id
                FROM unit_ownership o
                JOIN society_membership sm ON sm.tenant_id = o.tenant_id AND sm.id = o.membership_id
                WHERE o.tenant_id = ? AND sm.status = 'APPROVED' AND sm.membership_type = 'RESIDENT'
                  AND o.starts_on <= ? AND (o.ends_on IS NULL OR o.ends_on > ?)
                  AND (o.origin = 'RECORDED' OR o.confirmed_at IS NOT NULL)),
            ownership_chain AS (
                SELECT n.id AS current_id, n.tenant_id, n.unit_id, n.membership_id, n.starts_on, n.created_at, n.id AS row_id
                FROM owners_now n
                UNION
                SELECT c.current_id, c.tenant_id, c.unit_id, c.membership_id, p.starts_on, p.created_at, p.id
                FROM ownership_chain c
                JOIN unit_ownership p ON p.tenant_id = c.tenant_id AND p.unit_id = c.unit_id
                    AND p.membership_id = c.membership_id AND p.ends_on = c.starts_on AND p.id <> c.row_id),
            owners AS (
                SELECT DISTINCT ON (n.id) n.unit_id, n.membership_id, c.starts_on AS since, c.created_at AS recorded_at, n.id
                FROM owners_now n
                JOIN ownership_chain c ON c.current_id = n.id
                ORDER BY n.id, c.starts_on, c.created_at)""";

    /** Current stays on the record date, of approved resident members. */
    private static final String RESIDENTS = """
            residents AS (
                SELECT uo.unit_id, uo.membership_id, uo.moved_in_on AS since, uo.started_at AS recorded_at, uo.id
                FROM unit_occupancy uo
                JOIN society_membership sm ON sm.tenant_id = uo.tenant_id AND sm.id = uo.membership_id
                WHERE uo.tenant_id = ? AND sm.status = 'APPROVED' AND sm.membership_type = 'RESIDENT'
                  AND uo.moved_in_on <= ? AND (uo.moved_out_on IS NULL OR uo.moved_out_on > ?))""";

    private final JdbcTemplate jdbc;

    public LiveQuorumRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes changes to a meeting's voting set-up with the freezing of its roll, for the rest of the
     * caller's transaction, so an edit is either in the roll or refused.
     */
    public void lockMeetingVoting(UUID tenantId, UUID meetingId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", String.class,
                "societix.meeting-voting:" + tenantId + ":" + meetingId);
    }

    /**
     * Serializes changes to the society's vote weighting for the rest of the caller's transaction. Before
     * the first write there is no row for FOR UPDATE to lock, so two first writes would both read version 0.
     */
    public void lockVotingPolicy(UUID tenantId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", String.class,
                "societix.voting-policy:" + tenantId);
    }

    public Optional<VotingPolicy> policy(UUID tenantId, boolean forUpdate) {
        return jdbc.query(
                        "SELECT vote_weighting, version, updated_by, updated_at FROM governance_voting_policy WHERE tenant_id = ?"
                                + (forUpdate ? " FOR UPDATE" : ""),
                        (rs, row) -> new VotingPolicy(
                                VoteWeighting.valueOf(rs.getString("vote_weighting")),
                                rs.getLong("version"),
                                rs.getObject("updated_by", UUID.class),
                                rs.getTimestamp("updated_at").toInstant()),
                        tenantId)
                .stream().findFirst();
    }

    public void insertPolicy(UUID tenantId, VoteWeighting weighting, UUID actor) {
        jdbc.update("INSERT INTO governance_voting_policy (tenant_id, vote_weighting, updated_by) VALUES (?, ?, ?)",
                tenantId, weighting.name(), actor);
    }

    public void updatePolicy(UUID tenantId, VoteWeighting weighting, UUID actor) {
        jdbc.update("""
                UPDATE governance_voting_policy SET vote_weighting = ?, updated_by = ?, updated_at = now(), version = version + 1
                WHERE tenant_id = ?
                """, weighting.name(), actor, tenantId);
    }

    public Optional<MeetingVoting> meetingVoting(UUID tenantId, UUID meetingId, boolean forUpdate) {
        return jdbc.query(
                        "SELECT voter_pool, quorum_required, version, updated_by, updated_at FROM governance_meeting_voting "
                                + "WHERE tenant_id = ? AND meeting_id = ?" + (forUpdate ? " FOR UPDATE" : ""),
                        (rs, row) -> new MeetingVoting(
                                VoterPool.valueOf(rs.getString("voter_pool")),
                                rs.getObject("quorum_required", Integer.class),
                                rs.getLong("version"),
                                rs.getObject("updated_by", UUID.class),
                                rs.getTimestamp("updated_at").toInstant()),
                        tenantId, meetingId)
                .stream().findFirst();
    }

    public void insertMeetingVoting(UUID tenantId, UUID meetingId, VoterPool pool, Integer quorumRequired, UUID actor) {
        jdbc.update("""
                INSERT INTO governance_meeting_voting (tenant_id, meeting_id, voter_pool, quorum_required, updated_by)
                VALUES (?, ?, ?, ?, ?)
                """, tenantId, meetingId, pool.name(), quorumRequired, actor);
    }

    public void updateMeetingVoting(UUID tenantId, UUID meetingId, VoterPool pool, Integer quorumRequired, UUID actor) {
        jdbc.update("""
                UPDATE governance_meeting_voting
                SET voter_pool = ?, quorum_required = ?, updated_by = ?, updated_at = now(), version = version + 1
                WHERE tenant_id = ? AND meeting_id = ?
                """, pool.name(), quorumRequired, actor, tenantId, meetingId);
    }

    public Optional<VoterRoll> roll(UUID tenantId, UUID meetingId) {
        return jdbc.query("""
                        SELECT meeting_id, record_date, voter_pool, vote_weighting, total_weight, quorum_required,
                               quorum_rule, frozen_at, frozen_by, frozen_after_notice
                        FROM governance_voter_roll WHERE tenant_id = ? AND meeting_id = ?
                        """,
                        (rs, row) -> mapRoll(rs), tenantId, meetingId)
                .stream().findFirst();
    }

    /** The voters the pool and weighting give on the record date, in a stable order. */
    public List<Voter> voters(UUID tenantId, LocalDate recordDate, VoterPool pool, VoteWeighting weighting) {
        Date day = Date.valueOf(recordDate);
        String sql;
        List<Object> arguments = new ArrayList<>();
        switch (pool) {
            case COMMITTEE_MEMBERS -> {
                sql = """
                        SELECT sm.id AS membership_id, NULL::uuid AS unit_id FROM society_membership sm
                        WHERE sm.tenant_id = ? AND sm.status = 'APPROVED'
                          AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(sm.roles) role
                                      WHERE role IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER'))
                        ORDER BY sm.id
                        """;
                arguments.add(tenantId);
            }
            case ALL_OWNERS -> {
                sql = "WITH RECURSIVE " + OWNERS + "\n" + (weighting == VoteWeighting.PER_FLAT
                        // The flat's primary owner: the first owner recorded, as Shree proposed.
                        ? "SELECT DISTINCT ON (unit_id) membership_id, unit_id FROM owners "
                                + "ORDER BY unit_id, since, recorded_at, id"
                        : "SELECT DISTINCT membership_id, NULL::uuid AS unit_id FROM owners ORDER BY membership_id");
                arguments.addAll(List.of(tenantId, day, day));
            }
            case ALL_RESIDENTS -> {
                sql = "WITH RECURSIVE " + OWNERS + ",\n" + RESIDENTS + "\n" + (weighting == VoteWeighting.PER_FLAT
                        // An owned flat votes through its primary owner; a flat with no owner in the pool
                        // through its first resident.
                        ? """
                          SELECT DISTINCT ON (unit_id) membership_id, unit_id FROM (
                              SELECT unit_id, membership_id, 0 AS rank, since, recorded_at, id FROM owners
                              UNION ALL
                              SELECT unit_id, membership_id, 1 AS rank, since, recorded_at, id FROM residents) people
                          ORDER BY unit_id, rank, since, recorded_at, id
                          """
                        : """
                          SELECT DISTINCT membership_id, NULL::uuid AS unit_id FROM (
                              SELECT membership_id FROM owners UNION SELECT membership_id FROM residents) people
                          ORDER BY membership_id
                          """);
                arguments.addAll(List.of(tenantId, day, day, tenantId, day, day));
            }
            default -> throw new IllegalStateException("Unknown pool " + pool);
        }
        return jdbc.query(sql, (rs, row) -> new Voter(
                rs.getObject("membership_id", UUID.class), rs.getObject("unit_id", UUID.class)), arguments.toArray());
    }

    public void insertRoll(UUID tenantId, VoterRoll roll, List<Voter> voters) {
        jdbc.update("""
                INSERT INTO governance_voter_roll (tenant_id, meeting_id, record_date, voter_pool, vote_weighting,
                    total_weight, quorum_required, quorum_rule, frozen_at, frozen_by, frozen_after_notice)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId, roll.meetingId(), Date.valueOf(roll.recordDate()), roll.voterPool().name(),
                roll.voteWeighting().name(), roll.totalWeight(), roll.quorumRequired(), roll.quorumRule().name(),
                Timestamp.from(roll.frozenAt()), roll.frozenBy(), roll.frozenAfterNotice());
        jdbc.batchUpdate("""
                INSERT INTO governance_voter_roll_entry (id, tenant_id, meeting_id, membership_id, unit_id, weight)
                VALUES (?, ?, ?, ?, ?, 1)
                """,
                voters.stream().map(voter -> new Object[] {
                        UUID.randomUUID(), tenantId, roll.meetingId(), voter.membershipId(), voter.unitId()}).toList());
    }

    /** A page of the roll in membership, then flat order, after the given key. */
    public List<VoterRollEntry> entries(UUID tenantId, UUID meetingId, UUID afterMembership, UUID afterId, int limit) {
        List<Object> arguments = new ArrayList<>(List.of(tenantId, meetingId));
        String after = "";
        if (afterMembership != null) {
            after = " AND (e.membership_id, e.id) > (?, ?)";
            arguments.add(afterMembership);
            arguments.add(afterId);
        }
        arguments.add(limit);
        return jdbc.query("""
                SELECT e.id, e.membership_id, e.unit_id, su.unit_label, e.weight,
                       EXISTS (SELECT 1 FROM governance_meeting_attendance a
                               WHERE a.tenant_id = e.tenant_id AND a.meeting_id = e.meeting_id
                                 AND a.membership_id = e.membership_id AND a.checked_out_at IS NULL) AS present
                FROM governance_voter_roll_entry e
                LEFT JOIN society_unit su ON su.tenant_id = e.tenant_id AND su.id = e.unit_id
                WHERE e.tenant_id = ? AND e.meeting_id = ?""" + after + """

                ORDER BY e.membership_id, e.id
                LIMIT ?
                """,
                (rs, row) -> new VoterRollEntry(
                        rs.getObject("id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("unit_id", UUID.class),
                        rs.getString("unit_label"),
                        rs.getInt("weight"),
                        rs.getBoolean("present")),
                arguments.toArray());
    }

    public int rollWeightOf(UUID tenantId, UUID meetingId, UUID membershipId) {
        Integer weight = jdbc.queryForObject("""
                SELECT COALESCE(sum(weight), 0) FROM governance_voter_roll_entry
                WHERE tenant_id = ? AND meeting_id = ? AND membership_id = ?
                """, Integer.class, tenantId, meetingId, membershipId);
        return weight == null ? 0 : weight;
    }

    /** Records the member as present unless they already are; returns whether a row was added. */
    public boolean checkIn(UUID tenantId, UUID meetingId, UUID membershipId, UUID actor, Instant at) {
        return jdbc.update("""
                INSERT INTO governance_meeting_attendance (id, tenant_id, meeting_id, membership_id, checked_in_at, checked_in_by)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, meeting_id, membership_id) WHERE checked_out_at IS NULL DO NOTHING
                """, UUID.randomUUID(), tenantId, meetingId, membershipId, Timestamp.from(at), actor) == 1;
    }

    /** Closes the member's open attendance, if any; returns whether one was closed. */
    public boolean checkOut(UUID tenantId, UUID meetingId, UUID membershipId, UUID actor, Instant at) {
        return jdbc.update("""
                UPDATE governance_meeting_attendance SET checked_out_at = ?, checked_out_by = ?
                WHERE tenant_id = ? AND meeting_id = ? AND membership_id = ? AND checked_out_at IS NULL
                """, Timestamp.from(at), actor, tenantId, meetingId, membershipId) == 1;
    }

    /** The weight and number of members on the roll who are present now. */
    public int[] present(UUID tenantId, UUID meetingId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(sum(e.weight), 0) AS weight, count(DISTINCT e.membership_id) AS members
                FROM governance_voter_roll_entry e
                WHERE e.tenant_id = ? AND e.meeting_id = ?
                  AND EXISTS (SELECT 1 FROM governance_meeting_attendance a
                              WHERE a.tenant_id = e.tenant_id AND a.meeting_id = e.meeting_id
                                AND a.membership_id = e.membership_id AND a.checked_out_at IS NULL)
                """, (rs, row) -> new int[] {rs.getInt("weight"), rs.getInt("members")}, tenantId, meetingId);
    }

    private static VoterRoll mapRoll(ResultSet rs) throws SQLException {
        return new VoterRoll(
                rs.getObject("meeting_id", UUID.class),
                rs.getDate("record_date").toLocalDate(),
                VoterPool.valueOf(rs.getString("voter_pool")),
                VoteWeighting.valueOf(rs.getString("vote_weighting")),
                rs.getInt("total_weight"),
                rs.getInt("quorum_required"),
                QuorumRule.valueOf(rs.getString("quorum_rule")),
                rs.getTimestamp("frozen_at").toInstant(),
                rs.getObject("frozen_by", UUID.class),
                rs.getBoolean("frozen_after_notice"));
    }
}
