package com.societix.privacy.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * A member's privacy requests (SOC-143): access, correction, erasure, grievance and nomination. A
 * member raises a request and the grievance officer (the Secretary) answers it by its due date. An
 * erasure is approved by the officer and then carried out by {@link ErasureJob}; it can be approved
 * only after the member has left the society.
 */
@Service
public class DataRights {

    /** Days to answer an access or correction request (decided 27 Dec 2026). */
    static final int QUICK_DAYS = 7;
    /** Days to answer an erasure, grievance or nomination request. */
    static final int STANDARD_DAYS = 30;

    private static final String SELECT = """
            SELECT r.id, r.membership_id, m.display_name, r.kind, r.details, r.status, r.due_on,
                r.status IN ('OPEN', 'APPROVED') AND r.due_on < ? AS overdue, r.handled_by, r.handled_at, r.outcome,
                r.version, r.created_at
            FROM data_rights_request r JOIN society_membership m ON m.tenant_id = r.tenant_id AND m.id = r.membership_id
            WHERE r.tenant_id = ?
            """;
    private static final String BY_ID = SELECT + " AND r.id = ?";
    private static final String BY_ID_LOCKED = BY_ID + " FOR UPDATE OF r";
    private static final String MINE = SELECT + " AND r.membership_id = ? ORDER BY r.created_at DESC, r.id";
    private static final String LIST = SELECT + """
                AND (CAST(? AS text) IS NULL OR r.status = ?) AND (CAST(? AS text) IS NULL OR r.kind = ?)
                AND (CAST(? AS date) IS NULL OR (r.due_on, r.id) > (CAST(? AS date), CAST(? AS uuid)))
            ORDER BY r.due_on, r.id LIMIT ?
            """;
    /** A person is still a member while the membership is in use or they own or live in a flat. */
    static final String STILL_A_MEMBER = """
            SELECT m.status IN ('APPROVED', 'PENDING')
                OR EXISTS (SELECT 1 FROM unit_ownership o WHERE o.tenant_id = m.tenant_id AND o.membership_id = m.id
                           AND (o.ends_on IS NULL OR o.ends_on >= ?))
                OR EXISTS (SELECT 1 FROM unit_occupancy c WHERE c.tenant_id = m.tenant_id AND c.membership_id = m.id
                           AND c.ended_at IS NULL)
            FROM society_membership m WHERE m.tenant_id = ? AND m.id = ?
            """;
    private static final RowMapper<Request> REQUEST = DataRights::request;

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final BusinessCalendar calendar;
    private final SocietySettings settings;

    DataRights(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, BusinessCalendar calendar,
               SocietySettings settings) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.calendar = calendar;
        this.settings = settings;
    }

    public enum Kind {
        ACCESS(QUICK_DAYS), CORRECTION(QUICK_DAYS), ERASURE(STANDARD_DAYS), GRIEVANCE(STANDARD_DAYS),
        NOMINATION(STANDARD_DAYS);

        private final int answerWithinDays;

        Kind(int answerWithinDays) {
            this.answerWithinDays = answerWithinDays;
        }

        public int answerWithinDays() {
            return answerWithinDays;
        }
    }

    public enum Status { OPEN, APPROVED, COMPLETED, REJECTED }

    /** What the officer does with a request. APPROVE is for an erasure only. */
    public enum Decision { APPROVE, COMPLETE, REJECT }

    /** {@code overdue} is true while the request is unanswered after {@code dueOn}. */
    public record Request(UUID id, UUID membershipId, String memberName, Kind kind, String details, Status status,
                          LocalDate dueOn, boolean overdue, UUID handledBy, Instant handledAt, String outcome,
                          long version, Instant createdAt) {}

    /** Who answers privacy requests, how to reach them and by when each kind is answered. */
    public record GrievanceContact(String officerRole, List<String> officers, String contact,
                                   Map<Kind, Integer> answerWithinDays) {}

    @Transactional
    public Request submit(UUID tenant, UUID identity, Kind kind, String details) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        if (kind == Kind.ERASURE && !jdbc.queryForList("SELECT id FROM data_rights_request WHERE tenant_id = ?"
                + " AND membership_id = ? AND kind = 'ERASURE' AND status IN ('OPEN', 'APPROVED')", UUID.class, tenant,
                member).isEmpty()) {
            throw conflict("You already have an erasure request that has not been answered");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO data_rights_request (tenant_id, id, membership_id, kind, details, due_on)"
                + " VALUES (?, ?, ?, ?, ?, CAST(? AS date))", tenant, id, member, kind.name(), text(details),
                calendar.today(tenant).plusDays(kind.answerWithinDays()));
        return find(tenant, id, false);
    }

    @Transactional(readOnly = true)
    public List<Request> mine(UUID tenant, UUID identity) {
        tenantSql.setTenant(tenant);
        return jdbc.query(MINE, REQUEST, calendar.today(tenant), tenant, member(tenant, identity));
    }

    /** One of the caller's own requests; another member's request is not found. */
    @Transactional(readOnly = true)
    public Request mine(UUID tenant, UUID identity, UUID request) {
        tenantSql.setTenant(tenant);
        Request found = find(tenant, request, false);
        if (!found.membershipId().equals(member(tenant, identity))) {
            throw notFound();
        }
        return found;
    }

    /** Every request of the society, the one due first at the top. */
    @Transactional(readOnly = true)
    public CursorPage<Request> page(UUID tenant, Status status, Kind kind, String cursorKey, int limit) {
        tenantSql.setTenant(tenant);
        LocalDate afterDate = null;
        String afterId = null;
        if (cursorKey != null) {
            int split = cursorKey.indexOf('|');
            try {
                afterDate = LocalDate.parse(cursorKey.substring(0, Math.max(split, 0)));
                afterId = UUID.fromString(cursorKey.substring(split + 1)).toString();
            } catch (DateTimeParseException | IllegalArgumentException _) {
                throw Cursors.invalidCursor();
            }
        }
        String state = status == null ? null : status.name();
        String type = kind == null ? null : kind.name();
        return CursorPage.of(jdbc.query(LIST, REQUEST, calendar.today(tenant), tenant, state, state, type, type,
                afterDate, afterDate, afterId, limit + 1), limit, request -> request.dueOn() + "|" + request.id());
    }

    @Transactional(readOnly = true)
    public Request get(UUID tenant, UUID request) {
        tenantSql.setTenant(tenant);
        return find(tenant, request, false);
    }

    /**
     * The officer's answer at {@code expectedVersion}. Access, correction, grievance and nomination
     * requests are completed or rejected with an outcome. An erasure is approved or rejected; the job
     * completes it. An erasure cannot be approved while the person is still a member.
     */
    @Transactional
    public Request decide(UUID tenant, UUID identity, UUID request, long expectedVersion, Decision decision,
                          String outcome) {
        tenantSql.setTenant(tenant);
        UUID officer = member(tenant, identity);
        Request current = find(tenant, request, true);
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("privacy request", current.version());
        }
        if (current.status() != Status.OPEN) {
            throw conflict("This request has already been answered");
        }
        boolean erasure = current.kind() == Kind.ERASURE;
        if (decision == Decision.APPROVE && !erasure) {
            throw invalid("Only an erasure request is approved; complete or reject this one");
        }
        if (decision == Decision.COMPLETE && erasure) {
            throw invalid("An erasure request is approved, and then completed by the erasure job");
        }
        if (decision != Decision.APPROVE && text(outcome) == null) {
            throw invalid("outcome is required: tell the member what was done or why not");
        }
        if (decision == Decision.APPROVE && stillAMember(tenant, current.membershipId())) {
            throw conflict("This person is still a member or still owns or lives in a flat. Their data is needed"
                    + " to run the society and can be erased after they leave");
        }
        Status next = switch (decision) {
            case APPROVE -> Status.APPROVED;
            case COMPLETE -> Status.COMPLETED;
            case REJECT -> Status.REJECTED;
        };
        jdbc.update("UPDATE data_rights_request SET status = ?, handled_by = ?, handled_at = clock_timestamp(),"
                + " outcome = ?, version = version + 1 WHERE tenant_id = ? AND id = ?", next.name(), officer,
                text(outcome), tenant, request);
        return find(tenant, request, false);
    }

    @Transactional(readOnly = true)
    public GrievanceContact grievanceContact(UUID tenant) {
        tenantSql.setTenant(tenant);
        List<String> officers = jdbc.queryForList("SELECT display_name FROM society_membership WHERE tenant_id = ?"
                + " AND status = 'APPROVED' AND roles @> '[\"SECRETARY\"]'::jsonb AND display_name IS NOT NULL"
                + " ORDER BY display_name", String.class, tenant);
        JsonNode contact = settings.current(tenant, SettingKey.PRIVACY_GRIEVANCE_CONTACT).value();
        Map<Kind, Integer> days = new EnumMap<>(Kind.class);
        for (Kind kind : Kind.values()) {
            days.put(kind, kind.answerWithinDays());
        }
        return new GrievanceContact("SECRETARY", officers, contact == null || contact.isNull() ? null
                : contact.asString(), days);
    }

    boolean stillAMember(UUID tenant, UUID membership) {
        return Boolean.TRUE.equals(jdbc.query(STILL_A_MEMBER, (rs, row) -> rs.getBoolean(1), calendar.today(tenant),
                tenant, membership).stream().findFirst().orElse(Boolean.TRUE));
    }

    private Request find(UUID tenant, UUID request, boolean lock) {
        return jdbc.query(lock ? BY_ID_LOCKED : BY_ID, REQUEST, calendar.today(tenant), tenant, request).stream()
                .findFirst().orElseThrow(DataRights::notFound);
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static Request request(ResultSet rs, int row) throws SQLException {
        Timestamp handledAt = rs.getTimestamp("handled_at");
        return new Request(rs.getObject("id", UUID.class), rs.getObject("membership_id", UUID.class),
                rs.getString("display_name"), Kind.valueOf(rs.getString("kind")), rs.getString("details"),
                Status.valueOf(rs.getString("status")), rs.getObject("due_on", LocalDate.class),
                rs.getBoolean("overdue"), rs.getObject("handled_by", UUID.class),
                handledAt == null ? null : handledAt.toInstant(), rs.getString("outcome"), rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
