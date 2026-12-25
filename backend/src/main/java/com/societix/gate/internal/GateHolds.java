package com.societix.gate.internal;

import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Incident holds (SOC-141). A hold keeps one visit's personal data past the retention window until
 * it is released, for example while a complaint is investigated. The purge skips a held visit; once
 * the hold is released, the next purge deletes the data if its window has passed.
 */
@Service
public class GateHolds {

    private static final String SELECT_HOLD = "SELECT id, visit_id, reason, placed_by, placed_at, released_by,"
            + " released_at FROM gate_visit_hold WHERE tenant_id = ?";
    private static final RowMapper<Hold> HOLD = (rs, row) -> new Hold(
            GateVisits.id(rs, "id"), GateVisits.id(rs, "visit_id"), rs.getString("reason"),
            GateVisits.id(rs, "placed_by"), GateVisits.time(rs, "placed_at"),
            GateVisits.id(rs, "released_by"), GateVisits.time(rs, "released_at"));

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;

    GateHolds(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
    }

    public record Hold(UUID id, UUID visitId, String reason, UUID placedBy, Instant placedAt,
                       UUID releasedBy, Instant releasedAt) {}

    /** Places a hold on a visit. A visit already on hold keeps that hold, which is returned. */
    @Transactional
    public Hold place(UUID tenant, UUID identity, UUID visit, String reason) {
        tenantSql.setTenant(tenant);
        // Serialised with the purge, so a hold placed now is seen by a purge that starts after it.
        GateOperations.serializeWrites(jdbc, tenant);
        UUID member = member(tenant, identity);
        if (jdbc.queryForObject("SELECT count(*) FROM gate_visit WHERE tenant_id = ? AND id = ?",
                Integer.class, tenant, visit) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Gate record not found");
        }
        jdbc.update("""
                INSERT INTO gate_visit_hold (tenant_id, id, visit_id, reason, placed_by)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, visit_id) WHERE released_at IS NULL DO NOTHING
                """, tenant, UUID.randomUUID(), visit, reason.trim(), member);
        return jdbc.queryForObject(SELECT_HOLD + " AND visit_id = ? AND released_at IS NULL", HOLD, tenant, visit);
    }

    /** Releases a hold. Releasing it again changes nothing and returns the first release. */
    @Transactional
    public Hold release(UUID tenant, UUID identity, UUID hold) {
        tenantSql.setTenant(tenant);
        GateOperations.serializeWrites(jdbc, tenant);
        jdbc.update("UPDATE gate_visit_hold SET released_by = ? WHERE tenant_id = ? AND id = ? AND released_at IS NULL",
                member(tenant, identity), tenant, hold);
        return find(tenant, hold);
    }

    @Transactional(readOnly = true)
    public Hold get(UUID tenant, UUID hold) {
        tenantSql.setTenant(tenant);
        return find(tenant, hold);
    }

    /** Holds in force, oldest first, so a long-running hold stays visible. */
    @Transactional(readOnly = true)
    public List<Hold> active(UUID tenant) {
        tenantSql.setTenant(tenant);
        return jdbc.query(SELECT_HOLD + " AND released_at IS NULL ORDER BY placed_at, id", HOLD, tenant);
    }

    private Hold find(UUID tenant, UUID hold) {
        return jdbc.query(SELECT_HOLD + " AND id = ?", HOLD, tenant, hold).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Gate record not found"));
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }
}
