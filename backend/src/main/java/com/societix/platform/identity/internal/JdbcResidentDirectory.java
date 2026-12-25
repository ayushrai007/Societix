package com.societix.platform.identity.internal;

import com.societix.platform.identity.resident.ResidentDirectory;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The gate's view of occupied units. A unit's block (SOC-18) is part of its identity, so the block's name
 * is what the gate shows as {@code wing}; a unit without a block shows its legacy free-text wing.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
class JdbcResidentDirectory implements ResidentDirectory {
    private static final String ACTIVE_OCCUPANTS = """
            SELECT u.id AS unit_id, u.unit_label, COALESCE(b.name, u.wing) AS wing, u.floor_label,
                   o.id AS occupancy_id, m.identity_id
            FROM society_unit u
            LEFT JOIN society_block b ON b.tenant_id = u.tenant_id AND b.id = u.block_id
            JOIN unit_occupancy o ON o.tenant_id = u.tenant_id AND o.unit_id = u.id
            JOIN society_membership m ON m.tenant_id = o.tenant_id AND m.id = o.membership_id
            WHERE u.tenant_id = ? AND u.lifecycle_state = 'ACTIVE' AND o.ended_at IS NULL
              AND m.status = 'APPROVED' AND m.membership_type = 'RESIDENT'
            """;
    private final JdbcTemplate jdbc;

    JdbcResidentDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Unit> units(UUID tenantId, UUID after) {
        return jdbc.query("WITH active AS (" + ACTIVE_OCCUPANTS + ")" + """
                SELECT unit_id, unit_label, wing, floor_label,
                       encode(sha256(convert_to(string_agg(occupancy_id::text, ',' ORDER BY occupancy_id),
                           'UTF8')), 'hex') AS routing_version
                FROM active WHERE (?::uuid IS NULL OR unit_id > ?)
                GROUP BY unit_id, unit_label, wing, floor_label ORDER BY unit_id LIMIT 100
                """, (r, index) -> new Unit(r.getObject("unit_id", UUID.class), r.getString("unit_label"),
                r.getString("wing"), r.getString("floor_label"), r.getString("routing_version")),
                tenantId, after, after);
    }

    @Override
    public List<Occupant> occupants(UUID tenantId, UUID unitId) {
        return jdbc.query("WITH active AS (" + ACTIVE_OCCUPANTS + ")" + """
                SELECT occupancy_id, identity_id,
                       encode(sha256(convert_to(string_agg(occupancy_id::text, ',') OVER (
                           ORDER BY occupancy_id ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING
                       ), 'UTF8')), 'hex') AS routing_version
                FROM active WHERE unit_id = ?
                """, (r, index) -> new Occupant(r.getObject("occupancy_id", UUID.class),
                r.getObject("identity_id", UUID.class), r.getString("routing_version")), tenantId, unitId);
    }

    @Override
    public Optional<UUID> activeOccupancy(UUID tenantId, UUID residentId) {
        return jdbc.query("WITH active AS (" + ACTIVE_OCCUPANTS + ")" + """
                SELECT occupancy_id FROM active WHERE identity_id = ?
                """, (r, index) -> r.getObject("occupancy_id", UUID.class), tenantId, residentId)
                .stream().findFirst();
    }
}
