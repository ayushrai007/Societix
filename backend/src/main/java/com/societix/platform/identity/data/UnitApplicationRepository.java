package com.societix.platform.identity.data;

import com.societix.platform.identity.api.ProposedUnitDetails;
import com.societix.platform.identity.api.UnitApplicationRequest;
import com.societix.platform.identity.domain.UnitApplicationDetails;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.ResidenceRelationship;
import com.societix.platform.identity.domain.UnitRelationship;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UnitApplicationRepository {

    private static final String APPLICATION_COLUMNS = """
            ua.unit_id,
            COALESCE(ua.proposed_unit_label, su.unit_label) AS unit_label,
            COALESCE(ua.proposed_wing, su.wing) AS wing,
            COALESCE(ua.proposed_floor_label, su.floor_label) AS floor_label,
            COALESCE(ua.proposed_carpet_area_sqft, su.carpet_area_sqft) AS carpet_area_sqft,
            su.lifecycle_state,
            ua.relationship,
            COALESCE(ua.proposed_block_id, su.block_id) AS block_id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<UnitApplicationDetails> detailsMapper = this::mapDetails;

    public UnitApplicationRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UnitLifecycleState> selectableUnitState(UUID tenantId, UUID unitId) {
        return unitState(tenantId, unitId, false);
    }

    public Optional<UnitLifecycleState> lockUnitState(UUID tenantId, UUID unitId) {
        return unitState(tenantId, unitId, true);
    }

    private Optional<UnitLifecycleState> unitState(UUID tenantId, UUID unitId, boolean lock) {
        String lockClause = lock ? " FOR UPDATE" : "";
        return jdbc.query(
                        "SELECT lifecycle_state FROM society_unit WHERE tenant_id = :tenantId AND id = :unitId" + lockClause,
                        Map.of("tenantId", tenantId, "unitId", unitId),
                        (rs, row) -> UnitLifecycleState.valueOf(rs.getString(1)))
                .stream()
                .findFirst();
    }

    public void createApplication(UUID tenantId, UUID membershipId, UnitApplicationRequest request) {
        ProposedUnitDetails proposed = request.proposedUnit();
        jdbc.update(
                """
                INSERT INTO unit_application(
                    id, tenant_id, membership_id, unit_id, proposed_unit_label, proposed_wing,
                    proposed_floor_label, proposed_carpet_area_sqft, proposed_block_id, relationship)
                VALUES (
                    :id, :tenantId, :membershipId, :unitId, :label, :wing, :floorLabel, :area, :blockId,
                    :relationship)
                """,
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("membershipId", membershipId)
                        .addValue("unitId", request.unitId())
                        .addValue("label", proposed == null ? null : proposed.unitLabel())
                        .addValue("wing", proposed == null ? null : proposed.wing())
                        .addValue("floorLabel", proposed == null ? null : proposed.floorLabel())
                        .addValue("area", proposed == null ? null : proposed.carpetAreaSqft())
                        .addValue("blockId", proposed == null ? null : proposed.blockId())
                        .addValue("relationship", request.relationship().name()));
    }

    public boolean hasBlocks(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_block WHERE tenant_id = :tenantId)",
                Map.of("tenantId", tenantId),
                Boolean.class));
    }

    public boolean blockExists(UUID tenantId, UUID blockId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_block WHERE tenant_id = :tenantId AND id = :blockId)",
                Map.of("tenantId", tenantId, "blockId", blockId),
                Boolean.class));
    }

    public Map<UUID, UnitApplicationDetails> findPendingDetails(UUID tenantId) {
        return jdbc.query(
                """
                SELECT ua.membership_id, """ + APPLICATION_COLUMNS + """
                FROM unit_application ua
                JOIN society_membership sm ON sm.tenant_id = ua.tenant_id AND sm.id = ua.membership_id
                LEFT JOIN society_unit su ON su.tenant_id = ua.tenant_id AND su.id = ua.unit_id
                WHERE ua.tenant_id = :tenantId AND sm.status = 'PENDING'
                """,
                Map.of("tenantId", tenantId),
                (rs, row) -> Map.entry(rs.getObject("membership_id", UUID.class), mapDetails(rs, row)))
                .stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public Optional<UnitApplicationDetails> findForApproval(UUID tenantId, UUID membershipId) {
        return jdbc.query(
                        """
                        SELECT
                        """ + APPLICATION_COLUMNS + """
                        FROM unit_application ua
                        LEFT JOIN society_unit su ON su.tenant_id = ua.tenant_id AND su.id = ua.unit_id
                        WHERE ua.tenant_id = :tenantId AND ua.membership_id = :membershipId
                        FOR UPDATE OF ua
                        """,
                        Map.of("tenantId", tenantId, "membershipId", membershipId),
                        detailsMapper)
                .stream()
                .findFirst();
    }

    public void activateVacantUnit(UUID tenantId, UUID unitId) {
        jdbc.update(
                "UPDATE society_unit SET lifecycle_state = 'ACTIVE', updated_at = now() "
                        + "WHERE tenant_id = :tenantId AND id = :unitId AND lifecycle_state = 'VACANT'",
                Map.of("tenantId", tenantId, "unitId", unitId));
    }

    public UUID createProposedUnit(UUID tenantId, UnitApplicationDetails application) {
        UUID unitId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO society_unit(id, tenant_id, unit_label, wing, floor_label, carpet_area_sqft, block_id)
                VALUES (:id, :tenantId, :label, :wing, :floorLabel, :area, :blockId)
                """,
                new MapSqlParameterSource()
                        .addValue("id", unitId)
                        .addValue("tenantId", tenantId)
                        .addValue("label", application.unitLabel())
                        .addValue("wing", application.wing())
                        .addValue("floorLabel", application.floorLabel())
                        .addValue("area", application.carpetAreaSqft())
                        .addValue("blockId", application.blockId()));
        return unitId;
    }

    public void createOccupancy(UUID tenantId, UUID unitId, UUID membershipId, ResidenceRelationship relationship) {
        createOccupancy(tenantId, unitId, membershipId, relationship, null);
    }

    /** A stay from {@code movedInOn}, or from today in the society's calendar when it is {@code null}. */
    public void createOccupancy(
            UUID tenantId, UUID unitId, UUID membershipId, ResidenceRelationship relationship, java.time.LocalDate movedInOn) {
        jdbc.update(
                """
                INSERT INTO unit_occupancy(id, tenant_id, unit_id, membership_id, relationship, moved_in_on)
                VALUES (:id, :tenantId, :unitId, :membershipId, :relationship,
                        COALESCE(CAST(:movedInOn AS date), %s))
                """.formatted(TODAY),
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("membershipId", membershipId)
                        .addValue("relationship", relationship.name())
                        .addValue("movedInOn", movedInOn));
    }

    /**
     * Records an approved owner (SOC-17). A unit with no current owner becomes theirs outright. Where the
     * unit already has owners, approving a membership never changes their shares: the new owner's share
     * is unknown until the Secretary records the allocation with {@code PUT /units/{id}/owners/shares}.
     */
    public void createOwnership(UUID tenantId, UUID unitId, UUID membershipId) {
        jdbc.update(
                """
                INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on)
                SELECT gen_random_uuid(), :tenantId, :unitId, :membershipId,
                       CASE WHEN EXISTS (SELECT 1 FROM unit_ownership
                                         WHERE tenant_id = :tenantId AND unit_id = :unitId AND ends_on IS NULL)
                            THEN NULL ELSE 10000 END,
                       %s
                """.formatted(TODAY),
                Map.of("tenantId", tenantId, "unitId", unitId, "membershipId", membershipId));
    }

    /** Today in the society's calendar. Every society so far is in Asia/Kolkata. */
    private static final String TODAY = "(now() AT TIME ZONE 'Asia/Kolkata')::date";

    private UnitApplicationDetails mapDetails(ResultSet rs, int row) throws SQLException {
        String lifecycleState = rs.getString("lifecycle_state");
        return new UnitApplicationDetails(
                rs.getObject("unit_id", UUID.class),
                rs.getString("unit_label"),
                rs.getString("wing"),
                rs.getString("floor_label"),
                rs.getBigDecimal("carpet_area_sqft"),
                lifecycleState == null ? null : UnitLifecycleState.valueOf(lifecycleState),
                UnitRelationship.valueOf(rs.getString("relationship")),
                rs.getObject("block_id", UUID.class));
    }
}
