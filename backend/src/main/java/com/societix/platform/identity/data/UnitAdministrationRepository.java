package com.societix.platform.identity.data;

import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitOccupancyHistoryResponse;
import com.societix.platform.identity.api.UnitOwnerResponse;
import com.societix.platform.identity.api.UnitResidentResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.ResidenceRelationship;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UnitAdministrationRepository {

    private static final String UNIT_COLUMNS = "id, unit_label, wing, floor_label, carpet_area_sqft, lifecycle_state, version";

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<UnitResponse> unitMapper = this::mapUnit;

    public UnitAdministrationRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<UnitResponse> findPage(UUID tenantId, int page, int size) {
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + " FROM society_unit WHERE tenant_id = :tenantId ORDER BY unit_label, id LIMIT :size OFFSET :offset",
                Map.of("tenantId", tenantId, "size", size, "offset", (long) page * size),
                unitMapper);
    }

    public long count(UUID tenantId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM society_unit WHERE tenant_id = :tenantId",
                Map.of("tenantId", tenantId),
                Long.class);
        return count == null ? 0 : count;
    }

    public Optional<UnitResponse> findById(UUID tenantId, UUID unitId) {
        return jdbc.query(
                        "SELECT " + UNIT_COLUMNS + " FROM society_unit WHERE tenant_id = :tenantId AND id = :unitId",
                        Map.of("tenantId", tenantId, "unitId", unitId),
                        unitMapper)
                .stream()
                .findFirst();
    }

    public Optional<UnitResponse> lockById(UUID tenantId, UUID unitId) {
        return jdbc.query(
                        "SELECT " + UNIT_COLUMNS + " FROM society_unit WHERE tenant_id = :tenantId AND id = :unitId FOR UPDATE",
                        Map.of("tenantId", tenantId, "unitId", unitId),
                        unitMapper)
                .stream()
                .findFirst();
    }

    public List<UnitOccupancyHistoryResponse> findOccupancyHistory(UUID tenantId, UUID unitId, int page, int size) {
        return jdbc.query(
                """
                SELECT membership_id, relationship, moved_in_on, moved_out_on, started_at, ended_at
                FROM unit_occupancy
                WHERE tenant_id = :tenantId AND unit_id = :unitId
                ORDER BY started_at DESC, id DESC
                LIMIT :size OFFSET :offset
                """,
                Map.of("tenantId", tenantId, "unitId", unitId, "size", size, "offset", (long) page * size),
                this::mapOccupancy);
    }

    public long countOccupancies(UUID tenantId, UUID unitId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM unit_occupancy WHERE tenant_id = :tenantId AND unit_id = :unitId",
                Map.of("tenantId", tenantId, "unitId", unitId),
                Long.class);
        return count == null ? 0 : count;
    }

    public boolean hasActiveOccupancy(UUID tenantId, UUID unitId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM unit_occupancy WHERE tenant_id = :tenantId AND unit_id = :unitId AND ended_at IS NULL",
                Map.of("tenantId", tenantId, "unitId", unitId),
                Integer.class);
        return count != null && count > 0;
    }

    public List<UUID> findActiveOccupantMembershipIds(UUID tenantId, UUID unitId) {
        return jdbc.query(
                "SELECT membership_id FROM unit_occupancy "
                        + "WHERE tenant_id = :tenantId AND unit_id = :unitId AND ended_at IS NULL "
                        + "ORDER BY membership_id",
                Map.of("tenantId", tenantId, "unitId", unitId),
                (rs, row) -> rs.getObject("membership_id", UUID.class));
    }

    /** Ends every current stay in the unit; ownership is not touched (SOC-17). */
    public void endActiveOccupancies(UUID tenantId, UUID unitId) {
        jdbc.update(
                """
                UPDATE unit_occupancy
                SET ended_at = now(), moved_out_on = GREATEST(moved_in_on, (now() AT TIME ZONE 'Asia/Kolkata')::date)
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND ended_at IS NULL
                """,
                Map.of("tenantId", tenantId, "unitId", unitId));
    }

    public boolean isPendingResident(UUID tenantId, UUID membershipId) {
        Boolean pending = jdbc.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM society_membership
                               WHERE tenant_id = :tenantId AND id = :membershipId
                                 AND status = 'PENDING' AND membership_type = 'RESIDENT')
                """,
                Map.of("tenantId", tenantId, "membershipId", membershipId),
                Boolean.class);
        return Boolean.TRUE.equals(pending);
    }

    public boolean isApprovedResident(UUID tenantId, UUID membershipId) {
        Boolean approved = jdbc.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM society_membership
                               WHERE tenant_id = :tenantId AND id = :membershipId
                                 AND status = 'APPROVED' AND membership_type = 'RESIDENT')
                """,
                Map.of("tenantId", tenantId, "membershipId", membershipId),
                Boolean.class);
        return Boolean.TRUE.equals(approved);
    }

    /**
     * Locks the members' rows in id order, so that changes to one member's units run one at a time and
     * each sees the other's committed result before it decides on suspension (SOC-17).
     */
    public void lockMemberships(UUID tenantId, java.util.Collection<UUID> membershipIds) {
        if (membershipIds.isEmpty()) {
            return;
        }
        jdbc.query(
                """
                SELECT id FROM society_membership
                WHERE tenant_id = :tenantId AND id IN (:ids)
                ORDER BY id
                FOR UPDATE
                """,
                new MapSqlParameterSource().addValue("tenantId", tenantId).addValue("ids", membershipIds),
                row -> {});
    }

    /**
     * Whether the member keeps a relationship with any unit of the society, in the society's calendar:
     * a stay that has started and not ended, or an ownership that has not ended. A scheduled ownership
     * that starts later counts, so a member who moves out before it takes effect stays approved and
     * holds the unit's access from its start date without a separate reactivation (SOC-17).
     */
    public boolean hasActiveRelationship(UUID tenantId, UUID membershipId) {
        Boolean any = jdbc.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM unit_occupancy
                               WHERE tenant_id = :tenantId AND membership_id = :membershipId AND ended_at IS NULL
                                 AND moved_in_on <= (now() AT TIME ZONE 'Asia/Kolkata')::date)
                    OR EXISTS (SELECT 1 FROM unit_ownership
                               WHERE tenant_id = :tenantId AND membership_id = :membershipId
                                 AND (ends_on IS NULL OR ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date))
                """,
                Map.of("tenantId", tenantId, "membershipId", membershipId),
                Boolean.class);
        return Boolean.TRUE.equals(any);
    }

    /**
     * The version of the unit's ownership allocation: its number of ownership rows. Every change adds
     * rows and none is ever deleted, so the count only grows (SOC-50 optimistic concurrency).
     */
    public long ownershipVersion(UUID tenantId, UUID unitId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM unit_ownership WHERE tenant_id = :tenantId AND unit_id = :unitId",
                Map.of("tenantId", tenantId, "unitId", unitId),
                Long.class);
        return count == null ? 0 : count;
    }

    /** The latest start among all the unit's ownership rows, or {@code null} when it has none. */
    public java.time.LocalDate latestOwnershipStart(UUID tenantId, UUID unitId) {
        return jdbc.queryForObject(
                "SELECT max(starts_on) FROM unit_ownership WHERE tenant_id = :tenantId AND unit_id = :unitId",
                Map.of("tenantId", tenantId, "unitId", unitId),
                java.time.LocalDate.class);
    }

    /** Ends the unit's active ownership rows on {@code endsOn}, returning their members. */
    public List<UUID> endActiveOwnerships(UUID tenantId, UUID unitId, java.time.LocalDate endsOn) {
        return jdbc.queryForList(
                """
                UPDATE unit_ownership SET ends_on = :endsOn
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND ends_on IS NULL
                RETURNING membership_id
                """,
                Map.of("tenantId", tenantId, "unitId", unitId, "endsOn", endsOn),
                UUID.class);
    }

    /**
     * The unit's ownerships that have not ended (those in effect today and any scheduled to start) and
     * the allocation's version, read in one statement so both come from the same snapshot: a concurrent
     * change can never pair old shares with a newer version. An ownership a scheduled change ends stays
     * listed, with its end date, until that date.
     */
    public com.societix.platform.identity.api.UnitOwnersResponse findOwnersWithVersion(UUID tenantId, UUID unitId) {
        List<UnitOwnerResponse> owners = new java.util.ArrayList<>();
        long[] version = {0};
        jdbc.query(
                """
                SELECT allocation.version, owner.membership_id, owner.share_basis_points, owner.starts_on,
                       owner.ends_on, owner.origin, owner.confirmed_at
                FROM (SELECT count(*) AS version FROM unit_ownership
                      WHERE tenant_id = :tenantId AND unit_id = :unitId) allocation
                LEFT JOIN unit_ownership owner
                    ON owner.tenant_id = :tenantId AND owner.unit_id = :unitId
                   AND (owner.ends_on IS NULL
                        OR (owner.ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date AND owner.ends_on > owner.starts_on))
                ORDER BY owner.starts_on, owner.membership_id
                """,
                Map.of("tenantId", tenantId, "unitId", unitId),
                rs -> {
                    version[0] = rs.getLong("version");
                    UUID membershipId = rs.getObject("membership_id", UUID.class);
                    if (membershipId != null) {
                        owners.add(new UnitOwnerResponse(
                                membershipId,
                                rs.getObject("share_basis_points", Integer.class),
                                rs.getObject("starts_on", java.time.LocalDate.class),
                                rs.getObject("ends_on", java.time.LocalDate.class),
                                rs.getString("origin"),
                                "RECORDED".equals(rs.getString("origin")) || rs.getObject("confirmed_at") != null));
                    }
                });
        return new com.societix.platform.identity.api.UnitOwnersResponse(owners, null, version[0]);
    }

    public List<UnitOwnerResponse> findActiveOwners(UUID tenantId, UUID unitId) {
        return jdbc.query(
                """
                SELECT membership_id, share_basis_points, starts_on, ends_on, origin, confirmed_at FROM unit_ownership
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND ends_on IS NULL
                ORDER BY starts_on, membership_id
                """,
                Map.of("tenantId", tenantId, "unitId", unitId),
                (rs, row) -> new UnitOwnerResponse(
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("share_basis_points", Integer.class),
                        rs.getObject("starts_on", java.time.LocalDate.class),
                        rs.getObject("ends_on", java.time.LocalDate.class),
                        rs.getString("origin"),
                                "RECORDED".equals(rs.getString("origin")) || rs.getObject("confirmed_at") != null));
    }

    public List<UnitResidentResponse> findActiveResidents(UUID tenantId, UUID unitId) {
        return jdbc.query(
                """
                SELECT membership_id, relationship, moved_in_on FROM unit_occupancy
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND ended_at IS NULL
                ORDER BY moved_in_on, membership_id
                """,
                Map.of("tenantId", tenantId, "unitId", unitId),
                (rs, row) -> new UnitResidentResponse(
                        rs.getObject("membership_id", UUID.class),
                        ResidenceRelationship.valueOf(rs.getString("relationship")),
                        rs.getObject("moved_in_on", java.time.LocalDate.class)));
    }

    /**
     * Marks the member's unverified ownership rows of the unit that have not ended as confirmed by the
     * Secretary, keeping their dates and shares. Returns how many rows the member has that have not ended.
     */
    public int confirmLegacyOwnership(UUID tenantId, UUID unitId, UUID membershipId, String confirmedBy) {
        Map<String, Object> parameters = Map.of(
                "tenantId", tenantId, "unitId", unitId, "membershipId", membershipId, "confirmedBy", confirmedBy);
        jdbc.update(
                """
                UPDATE unit_ownership SET confirmed_at = now(), confirmed_by = :confirmedBy
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND membership_id = :membershipId
                  AND origin = 'LEGACY_RESIDENCE' AND confirmed_at IS NULL
                  AND (ends_on IS NULL OR ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date)
                """,
                parameters);
        Integer open = jdbc.queryForObject(
                """
                SELECT count(*) FROM unit_ownership
                WHERE tenant_id = :tenantId AND unit_id = :unitId AND membership_id = :membershipId
                  AND (ends_on IS NULL OR ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date)
                """,
                parameters,
                Integer.class);
        return open == null ? 0 : open;
    }

    public void insertOwnership(UUID tenantId, UUID unitId, UUID membershipId, int shareBasisPoints, java.time.LocalDate startsOn) {
        jdbc.update(
                """
                INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on)
                VALUES (:id, :tenantId, :unitId, :membershipId, :share,
                        COALESCE(CAST(:startsOn AS date), (now() AT TIME ZONE 'Asia/Kolkata')::date))
                """,
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("membershipId", membershipId)
                        .addValue("share", shareBasisPoints)
                        .addValue("startsOn", startsOn));
    }

    public void insertOccupancy(
            UUID tenantId, UUID unitId, UUID membershipId, ResidenceRelationship relationship, java.time.LocalDate movedInOn) {
        jdbc.update(
                """
                INSERT INTO unit_occupancy (id, tenant_id, unit_id, membership_id, relationship, moved_in_on)
                VALUES (:id, :tenantId, :unitId, :membershipId, :relationship,
                        COALESCE(CAST(:movedInOn AS date), (now() AT TIME ZONE 'Asia/Kolkata')::date))
                """,
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("membershipId", membershipId)
                        .addValue("relationship", relationship.name())
                        .addValue("movedInOn", movedInOn));
    }

    public void updateLifecycle(UUID tenantId, UUID unitId, UnitLifecycleState state) {
        jdbc.update(
                "UPDATE society_unit SET lifecycle_state = :state, updated_at = now() WHERE tenant_id = :tenantId AND id = :unitId",
                Map.of("tenantId", tenantId, "unitId", unitId, "state", state.name()));
    }

    public void update(UUID tenantId, UUID unitId, UnitUpdateRequest request) {
        jdbc.update(
                """
                UPDATE society_unit
                SET unit_label = :unitLabel, wing = :wing, floor_label = :floorLabel,
                    carpet_area_sqft = :carpetAreaSqft, updated_at = now()
                WHERE tenant_id = :tenantId AND id = :unitId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("unitLabel", request.unitLabel())
                        .addValue("wing", request.wing())
                        .addValue("floorLabel", request.floorLabel())
                        .addValue("carpetAreaSqft", request.carpetAreaSqft()));
    }

    private UnitResponse mapUnit(ResultSet rs, int row) throws SQLException {
        return new UnitResponse(
                rs.getObject("id", UUID.class),
                rs.getString("unit_label"),
                rs.getString("wing"),
                rs.getString("floor_label"),
                rs.getBigDecimal("carpet_area_sqft"),
                UnitLifecycleState.valueOf(rs.getString("lifecycle_state")),
                rs.getLong("version"));
    }

    private UnitOccupancyHistoryResponse mapOccupancy(ResultSet rs, int row) throws SQLException {
        return new UnitOccupancyHistoryResponse(
                rs.getObject("membership_id", UUID.class),
                ResidenceRelationship.valueOf(rs.getString("relationship")),
                rs.getObject("moved_in_on", java.time.LocalDate.class),
                rs.getObject("moved_out_on", java.time.LocalDate.class),
                rs.getObject("started_at", java.time.OffsetDateTime.class),
                rs.getObject("ended_at", java.time.OffsetDateTime.class));
    }

}
