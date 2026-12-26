package com.societix.governance.data;

import com.societix.governance.domain.CommitteeTerm;
import com.societix.governance.domain.CommitteeTermStatus;
import com.societix.platform.identity.domain.Role;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Committee terms and their seats. */
@Repository
public class CommitteeTermRepository {

    private static final String SELECT = """
            SELECT id, status, elected_on, starts_on, ends_on, recorded_by_membership_id, created_at
            FROM committee_term
            """;

    private final JdbcTemplate jdbcTemplate;

    public CommitteeTermRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Inserts the term and its seats; returns false if the society already has a term in that status. */
    public boolean insert(UUID tenantId, CommitteeTerm term) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO committee_term(
                    id, tenant_id, status, elected_on, starts_on, ends_on, recorded_by_membership_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """,
                term.id(),
                tenantId,
                term.status().name(),
                term.electedOn(),
                term.startsOn(),
                term.endsOn(),
                term.recordedByMembershipId(),
                Timestamp.from(term.createdAt()));
        if (inserted != 1) {
            return false;
        }
        for (CommitteeTerm.Seat seat : term.seats()) {
            jdbcTemplate.update(
                    "INSERT INTO committee_term_seat(tenant_id, term_id, membership_id, role, post_title) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    tenantId,
                    term.id(),
                    seat.membershipId(),
                    seat.role().name(),
                    seat.postTitle());
        }
        return true;
    }

    public Optional<CommitteeTerm> find(UUID termId) {
        return withSeats(jdbcTemplate.query(SELECT + " WHERE id = ?", this::map, termId)).stream().findFirst();
    }

    public Optional<CommitteeTerm> active() {
        return withSeats(jdbcTemplate.query(SELECT + " WHERE status = 'ACTIVE'", this::map)).stream().findFirst();
    }

    /** One page, newest first; fetches one extra row so the caller can tell if more exist. */
    public List<CommitteeTerm> page(int page, int size) {
        return withSeats(jdbcTemplate.query(
                SELECT + " ORDER BY created_at DESC, id LIMIT ? OFFSET ?", this::map, size + 1, (long) page * size));
    }

    public int activate(UUID termId, LocalDate startsOn) {
        return jdbcTemplate.update(
                "UPDATE committee_term SET status = 'ACTIVE', starts_on = ? WHERE id = ? AND status = 'PROPOSED'",
                startsOn,
                termId);
    }

    public int end(UUID termId, LocalDate endsOn) {
        return jdbcTemplate.update(
                "UPDATE committee_term SET status = 'ENDED', ends_on = ? WHERE id = ? AND status = 'ACTIVE'",
                endsOn,
                termId);
    }

    public int withdraw(UUID termId) {
        return jdbcTemplate.update(
                "UPDATE committee_term SET status = 'WITHDRAWN' WHERE id = ? AND status = 'PROPOSED'", termId);
    }

    private List<CommitteeTerm> withSeats(List<CommitteeTerm> terms) {
        return terms.stream()
                .map(term -> new CommitteeTerm(
                        term.id(),
                        term.status(),
                        term.electedOn(),
                        term.startsOn(),
                        term.endsOn(),
                        term.recordedByMembershipId(),
                        term.createdAt(),
                        jdbcTemplate.query(
                                "SELECT membership_id, role, post_title FROM committee_term_seat "
                                        + "WHERE term_id = ? ORDER BY role, membership_id",
                                (rs, rowNumber) -> new CommitteeTerm.Seat(
                                        rs.getObject("membership_id", UUID.class), Role.valueOf(rs.getString("role")),
                                        rs.getString("post_title")),
                                term.id())))
                .toList();
    }

    private CommitteeTerm map(ResultSet rs, int rowNumber) throws SQLException {
        return new CommitteeTerm(
                rs.getObject("id", UUID.class),
                CommitteeTermStatus.valueOf(rs.getString("status")),
                rs.getObject("elected_on", LocalDate.class),
                rs.getObject("starts_on", LocalDate.class),
                rs.getObject("ends_on", LocalDate.class),
                rs.getObject("recorded_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                List.of());
    }
}
