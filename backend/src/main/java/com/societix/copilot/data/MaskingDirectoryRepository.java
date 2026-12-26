package com.societix.copilot.data;

import com.societix.copilot.domain.PersonalDataMasker;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The society's own directory, read to mask a copilot question (SOC-181): its members' names, its
 * workers' names (SOC-125; every status, as a rejected or inactive worker is still a person), the visitor
 * names its guards recorded on the most recent check-ins ([Decided 2026-12-26]), its units' labels with
 * their block and wing, and its vehicles' registration numbers, retired ones included. One statement, so
 * the transaction's {@code statement_timeout} bounds the whole read. It runs as the runtime role under RLS
 * and filters by the society as well, so another society's directory is never read.
 *
 * <p>Visitors are bounded twice: check-ins received in the last {@link #RECENT_VISITOR_DAYS} days (the
 * longest gate retention, after which the name is erased anyway) and at most {@link #RECENT_VISITORS} of
 * them, newest first by the operation cursor. A name already erased by retention is not read.
 *
 * <p>Phone numbers and e-mail addresses are not read: they are stored encrypted, and the masker's patterns
 * find every Indian phone number and e-mail address without them. What is read is used for that one
 * question and dropped; it is not cached, logged or stored.
 */
@Repository
public class MaskingDirectoryRepository {

    /** The name V26 gives members who joined before names were asked for; it names nobody. */
    static final String NO_NAME = "Name not given";

    /** How many of the newest check-ins' visitor names are read. */
    static final int RECENT_VISITORS = 500;

    /** How far back a check-in counts as recent: the longest a society may keep a visitor's name. */
    static final int RECENT_VISITOR_DAYS = 30;

    private final JdbcTemplate jdbcTemplate;

    public MaskingDirectoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** The directory of {@code societyId}; the caller sets the transaction's society and time limit. */
    public PersonalDataMasker.Directory read(UUID societyId) {
        List<String> names = new ArrayList<>();
        List<PersonalDataMasker.Unit> units = new ArrayList<>();
        List<String> vehicles = new ArrayList<>();
        jdbcTemplate.query(
                """
                SELECT 'P' AS kind, m.display_name AS a, NULL AS b, NULL AS c
                FROM society_membership m WHERE m.tenant_id = ? AND m.display_name <> ?
                UNION ALL
                SELECT 'P', w.display_name, NULL, NULL FROM worker w WHERE w.tenant_id = ?
                UNION ALL
                SELECT 'P', recent.visitor_name, NULL, NULL FROM (
                    SELECT o.visitor_name FROM gate_operation o
                    WHERE o.tenant_id = ? AND o.kind = 'CHECK_IN' AND o.visitor_name IS NOT NULL
                      AND o.received_at >= now() - make_interval(days => ?)
                    ORDER BY o.cursor DESC LIMIT ?) recent
                UNION ALL
                SELECT 'U', u.unit_label, b.name, u.wing
                FROM society_unit u LEFT JOIN society_block b ON b.tenant_id = u.tenant_id AND b.id = u.block_id
                WHERE u.tenant_id = ?
                UNION ALL
                SELECT 'V', v.registration_no_normalised, NULL, NULL FROM vehicle v WHERE v.tenant_id = ?
                """,
                row -> {
                    switch (row.getString("kind")) {
                        case "P" -> names.add(row.getString("a"));
                        case "U" -> units.add(new PersonalDataMasker.Unit(row.getString("a"), row.getString("b"),
                                row.getString("c")));
                        default -> vehicles.add(row.getString("a"));
                    }
                },
                societyId, NO_NAME, societyId, societyId, RECENT_VISITOR_DAYS, RECENT_VISITORS, societyId, societyId);
        return new PersonalDataMasker.Directory(names, units, vehicles);
    }
}
