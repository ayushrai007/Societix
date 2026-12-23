package com.societix.platform.authorization;

import com.societix.platform.identity.domain.TenantSql;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Who may do what with a unit (PLT-02, SOC-19). Access comes only from the member's own dated
 * ownership and residence rows on the given day, never from a role alone: an owner of B-1204 may view
 * its dues and not B-1205's. A unit the member may not use for the purpose is reported as not found
 * (404), so its existence is not revealed. The matrix is documented in docs/api/authorization.md.
 */
@Component
public class UnitAccessPolicy {

    /** The purpose x relationship matrix. A purpose is allowed when any of the member's relationships allows it. */
    static final Map<UnitRelationshipKind, Set<UnitPurpose>> MATRIX = matrix();

    private static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantSql tenantSql;

    public UnitAccessPolicy(NamedParameterJdbcTemplate jdbc, TenantSql tenantSql) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
    }

    /** What the member may do with the unit today; empty when they have no relationship to it. */
    @Transactional(readOnly = true)
    public Optional<UnitAccess> access(UUID tenantId, UUID membershipId, UUID unitId) {
        return access(tenantId, membershipId, unitId, today());
    }

    @Transactional(readOnly = true)
    public Optional<UnitAccess> access(UUID tenantId, UUID membershipId, UUID unitId, LocalDate on) {
        return units(tenantId, membershipId, unitId, on).stream().findFirst();
    }

    /** Every unit the member has a relationship to on {@code on}, by label. */
    @Transactional(readOnly = true)
    public List<UnitAccess> units(UUID tenantId, UUID membershipId, LocalDate on) {
        return units(tenantId, membershipId, null, on);
    }

    /** Whether the member may use the unit for {@code purpose} on {@code on}. Opens its own tenant-bound transaction. */
    @Transactional(readOnly = true)
    public boolean allows(UUID tenantId, UUID membershipId, UUID unitId, UnitPurpose purpose, LocalDate on) {
        return access(tenantId, membershipId, unitId, on).map(access -> access.allows(purpose)).orElse(false);
    }

    /**
     * Returns the member's access to the unit, or throws 404 when they may not use it for {@code purpose}.
     * Every {@code /me/units/{unitId}/...} endpoint calls this first.
     */
    @Transactional(readOnly = true)
    public UnitAccess require(UUID tenantId, UUID membershipId, UUID unitId, UnitPurpose purpose) {
        return access(tenantId, membershipId, unitId)
                .filter(access -> purpose == null || access.allows(purpose))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
    }

    public static LocalDate today() {
        return LocalDate.now(SOCIETY_ZONE);
    }

    private List<UnitAccess> units(UUID tenantId, UUID membershipId, UUID unitId, LocalDate on) {
        tenantSql.setTenant(tenantId);
        Map<String, Object> parameters = new java.util.HashMap<>();
        parameters.put("tenantId", tenantId);
        parameters.put("membershipId", membershipId);
        parameters.put("unitId", unitId);
        parameters.put("on", on);
        List<Map.Entry<UUID, Map.Entry<String, UnitRelationshipKind>>> rows = jdbc.query(
                """
                SELECT r.unit_id, su.unit_label, r.kind
                FROM (
                    SELECT unit_id,
                           -- A confirmation counts from its own (society) date, never back in time:
                           -- a voter roll frozen on an earlier date stays as it was.
                           CASE WHEN origin = 'LEGACY_RESIDENCE'
                                     AND (confirmed_at IS NULL
                                          OR (confirmed_at AT TIME ZONE 'Asia/Kolkata')::date > :on)
                                THEN 'UNVERIFIED_OWNER' ELSE 'OWNER' END AS kind
                    FROM unit_ownership
                    WHERE tenant_id = :tenantId AND membership_id = :membershipId
                      AND starts_on <= :on AND (ends_on IS NULL OR :on < ends_on)
                    UNION
                    SELECT unit_id, relationship FROM unit_occupancy
                    WHERE tenant_id = :tenantId AND membership_id = :membershipId
                      AND moved_in_on <= :on AND (moved_out_on IS NULL OR :on < moved_out_on)
                ) r
                JOIN society_unit su ON su.tenant_id = :tenantId AND su.id = r.unit_id
                JOIN society_membership sm ON sm.tenant_id = :tenantId AND sm.id = :membershipId
                WHERE sm.status = 'APPROVED' AND sm.membership_type = 'RESIDENT'
                  AND (CAST(:unitId AS uuid) IS NULL OR r.unit_id = :unitId)
                ORDER BY su.unit_label, r.unit_id
                """,
                parameters,
                (rs, row) -> Map.entry(
                        rs.getObject("unit_id", UUID.class),
                        Map.entry(rs.getString("unit_label"), UnitRelationshipKind.valueOf(rs.getString("kind")))));
        Map<UUID, String> labels = new LinkedHashMap<>();
        Map<UUID, Set<UnitRelationshipKind>> kinds = new LinkedHashMap<>();
        for (var row : rows) {
            labels.put(row.getKey(), row.getValue().getKey());
            kinds.computeIfAbsent(row.getKey(), ignored -> EnumSet.noneOf(UnitRelationshipKind.class))
                    .add(row.getValue().getValue());
        }
        return kinds.entrySet().stream()
                .map(entry -> new UnitAccess(
                        entry.getKey(), labels.get(entry.getKey()), Set.copyOf(entry.getValue()), purposes(entry.getValue())))
                .toList();
    }

    static Set<UnitPurpose> purposes(Set<UnitRelationshipKind> relationships) {
        EnumSet<UnitPurpose> allowed = EnumSet.noneOf(UnitPurpose.class);
        relationships.forEach(kind -> allowed.addAll(MATRIX.get(kind)));
        return Set.copyOf(allowed);
    }

    private static Map<UnitRelationshipKind, Set<UnitPurpose>> matrix() {
        Map<UnitRelationshipKind, Set<UnitPurpose>> matrix = new EnumMap<>(UnitRelationshipKind.class);
        // An owner who does not live there: dues, payment, voting and tickets, but not the gate or bookings.
        matrix.put(UnitRelationshipKind.OWNER, EnumSet.of(
                UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET, UnitPurpose.VOTE));
        // Ownership inferred from old residence records keeps what owners had before SOC-17 (dues, payment,
        // tickets) but gives no vote until the Secretary confirms it.
        matrix.put(UnitRelationshipKind.UNVERIFIED_OWNER, EnumSet.of(
                UnitPurpose.VIEW_DUES, UnitPurpose.PAY, UnitPurpose.RAISE_TICKET));
        matrix.put(UnitRelationshipKind.OWNER_RESIDENT, EnumSet.of(
                UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK));
        // A tenant must not see the landlord's arrears or vote; they may pay what is billed to them later.
        matrix.put(UnitRelationshipKind.TENANT, EnumSet.of(
                UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK));
        matrix.put(UnitRelationshipKind.FAMILY, EnumSet.of(
                UnitPurpose.APPROVE_VISITOR, UnitPurpose.RAISE_TICKET, UnitPurpose.BOOK));
        matrix.put(UnitRelationshipKind.CARETAKER, EnumSet.of(UnitPurpose.APPROVE_VISITOR));
        matrix.replaceAll((kind, purposes) -> Set.copyOf(purposes));
        return Map.copyOf(matrix);
    }
}
