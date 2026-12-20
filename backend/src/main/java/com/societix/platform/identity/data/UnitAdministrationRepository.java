package com.societix.platform.identity.data;

import com.societix.platform.identity.api.BlockRequest;
import com.societix.platform.identity.api.BlockResponse;
import com.societix.platform.identity.api.UnitLabelHistoryResponse;
import com.societix.platform.identity.api.UnitMeterRequest;
import com.societix.platform.identity.api.UnitMeterResponse;
import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitOccupancyHistoryResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.domain.BlockKind;
import com.societix.platform.identity.domain.MeterKind;
import com.societix.platform.identity.domain.UnitLifecycleState;
import com.societix.platform.identity.domain.UnitType;
import com.societix.platform.identity.domain.UnitRelationship;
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

    private static final String UNIT_COLUMNS = "su.id, su.block_id, sb.name AS block_name, su.unit_label, su.wing, "
            + "su.floor_label, su.carpet_area_sqft, su.lifecycle_state, su.version, su.unit_type, "
            + "su.super_builtup_area_sqft, su.bedrooms, su.intercom_extension, su.billing_address";
    private static final String UNIT_FROM =
            " FROM society_unit su LEFT JOIN society_block sb ON sb.tenant_id = su.tenant_id AND sb.id = su.block_id";
    /** Blocks in their sort order, then units by label; a society without blocks lists by label. */
    private static final String UNIT_ORDER = " ORDER BY sb.sort_order NULLS FIRST, sb.name NULLS FIRST, su.unit_label, su.id";

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<UnitResponse> unitMapper = this::mapUnit;

    public UnitAdministrationRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<UnitResponse> findPage(UUID tenantId, int page, int size) {
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + UNIT_FROM + " WHERE su.tenant_id = :tenantId" + UNIT_ORDER + " LIMIT :size OFFSET :offset",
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
                        "SELECT " + UNIT_COLUMNS + UNIT_FROM + " WHERE su.tenant_id = :tenantId AND su.id = :unitId",
                        Map.of("tenantId", tenantId, "unitId", unitId),
                        unitMapper)
                .stream()
                .findFirst();
    }

    public Optional<UnitResponse> lockById(UUID tenantId, UUID unitId) {
        return jdbc.query(
                        "SELECT " + UNIT_COLUMNS + UNIT_FROM + " WHERE su.tenant_id = :tenantId AND su.id = :unitId FOR UPDATE OF su",
                        Map.of("tenantId", tenantId, "unitId", unitId),
                        unitMapper)
                .stream()
                .findFirst();
    }

    public List<UnitOccupancyHistoryResponse> findOccupancyHistory(UUID tenantId, UUID unitId, int page, int size) {
        return jdbc.query(
                """
                SELECT membership_id, relationship, started_at, ended_at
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

    public void endActiveOccupancies(UUID tenantId, UUID unitId) {
        jdbc.update(
                "UPDATE unit_occupancy SET ended_at = now() WHERE tenant_id = :tenantId AND unit_id = :unitId AND ended_at IS NULL",
                Map.of("tenantId", tenantId, "unitId", unitId));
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
                    carpet_area_sqft = :carpetAreaSqft, block_id = :blockId, unit_type = :unitType,
                    super_builtup_area_sqft = :superBuiltupAreaSqft, bedrooms = :bedrooms,
                    intercom_extension = :intercomExtension, billing_address = :billingAddress, updated_at = now()
                WHERE tenant_id = :tenantId AND id = :unitId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("unitLabel", request.unitLabel())
                        .addValue("wing", request.wing())
                        .addValue("floorLabel", request.floorLabel())
                        .addValue("carpetAreaSqft", request.carpetAreaSqft())
                        .addValue("blockId", request.blockId())
                        .addValue("unitType", request.unitType() == null ? null : request.unitType().name())
                        .addValue("superBuiltupAreaSqft", request.superBuiltupAreaSqft())
                        .addValue("bedrooms", request.bedrooms())
                        .addValue("intercomExtension", request.intercomExtension())
                        .addValue("billingAddress", request.billingAddress()));
    }

    /** Keeps the unit's current (block, label) as history before it changes (SOC-18). */
    public void recordLabel(UUID tenantId, UUID unitId, UUID blockId, String unitLabel) {
        jdbc.update(
                """
                INSERT INTO unit_label_history (id, tenant_id, unit_id, block_id, unit_label)
                VALUES (:id, :tenantId, :unitId, :blockId, :unitLabel)
                """,
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("blockId", blockId)
                        .addValue("unitLabel", unitLabel));
    }

    public List<UnitLabelHistoryResponse> findLabelHistory(UUID tenantId, UUID unitId) {
        return jdbc.query(
                """
                SELECT block_id, unit_label, valid_until FROM unit_label_history
                WHERE tenant_id = :tenantId AND unit_id = :unitId ORDER BY valid_until DESC, id
                """,
                Map.of("tenantId", tenantId, "unitId", unitId),
                (rs, row) -> new UnitLabelHistoryResponse(
                        rs.getObject("block_id", UUID.class),
                        rs.getString("unit_label"),
                        rs.getObject("valid_until", java.time.OffsetDateTime.class)));
    }

    public boolean blockExists(UUID tenantId, UUID blockId) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_block WHERE tenant_id = :tenantId AND id = :blockId)",
                Map.of("tenantId", tenantId, "blockId", blockId),
                Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    public List<BlockResponse> findBlocks(UUID tenantId) {
        return jdbc.query(
                "SELECT id, name, kind, sort_order FROM society_block WHERE tenant_id = :tenantId ORDER BY sort_order, name, id",
                Map.of("tenantId", tenantId),
                (rs, row) -> new BlockResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        BlockKind.valueOf(rs.getString("kind")),
                        rs.getInt("sort_order")));
    }

    public BlockResponse insertBlock(UUID tenantId, BlockRequest request) {
        UUID id = UUID.randomUUID();
        int sortOrder = request.sortOrder() == null ? 0 : request.sortOrder();
        jdbc.update(
                "INSERT INTO society_block (id, tenant_id, name, kind, sort_order) VALUES (:id, :tenantId, :name, :kind, :sortOrder)",
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("tenantId", tenantId)
                        .addValue("name", request.name().strip())
                        .addValue("kind", request.kind().name())
                        .addValue("sortOrder", sortOrder));
        return new BlockResponse(id, request.name().strip(), request.kind(), sortOrder);
    }

    public List<UnitResponse> findUnitsInBlock(UUID tenantId, UUID blockId) {
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + UNIT_FROM + " WHERE su.tenant_id = :tenantId AND su.block_id = :blockId" + UNIT_ORDER,
                Map.of("tenantId", tenantId, "blockId", blockId),
                unitMapper);
    }

    public List<UnitMeterResponse> findMeters(UUID tenantId, UUID unitId) {
        return jdbc.query(
                "SELECT id, meter_kind, meter_number FROM unit_meter WHERE tenant_id = :tenantId AND unit_id = :unitId "
                        + "ORDER BY meter_kind, meter_number",
                Map.of("tenantId", tenantId, "unitId", unitId),
                (rs, row) -> new UnitMeterResponse(
                        rs.getObject("id", UUID.class),
                        MeterKind.valueOf(rs.getString("meter_kind")),
                        rs.getString("meter_number")));
    }

    public void insertMeter(UUID tenantId, UUID unitId, UnitMeterRequest request) {
        jdbc.update(
                """
                INSERT INTO unit_meter (id, tenant_id, unit_id, meter_kind, meter_number)
                VALUES (:id, :tenantId, :unitId, :kind, :number)
                """,
                new MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tenantId", tenantId)
                        .addValue("unitId", unitId)
                        .addValue("kind", request.meterKind().name())
                        .addValue("number", request.meterNumber().strip()));
    }

    private UnitResponse mapUnit(ResultSet rs, int row) throws SQLException {
        String unitType = rs.getString("unit_type");
        return new UnitResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("block_id", UUID.class),
                rs.getString("block_name"),
                rs.getString("unit_label"),
                rs.getString("wing"),
                rs.getString("floor_label"),
                rs.getBigDecimal("carpet_area_sqft"),
                UnitLifecycleState.valueOf(rs.getString("lifecycle_state")),
                rs.getLong("version"),
                unitType == null ? null : UnitType.valueOf(unitType),
                rs.getBigDecimal("super_builtup_area_sqft"),
                rs.getObject("bedrooms", Integer.class),
                rs.getString("intercom_extension"),
                rs.getString("billing_address"));
    }

    private UnitOccupancyHistoryResponse mapOccupancy(ResultSet rs, int row) throws SQLException {
        return new UnitOccupancyHistoryResponse(
                rs.getObject("membership_id", UUID.class),
                UnitRelationship.valueOf(rs.getString("relationship")),
                rs.getObject("started_at", java.time.OffsetDateTime.class),
                rs.getObject("ended_at", java.time.OffsetDateTime.class));
    }

}
