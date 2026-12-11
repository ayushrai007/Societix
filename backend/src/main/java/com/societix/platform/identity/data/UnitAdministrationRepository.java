package com.societix.platform.identity.data;

import com.societix.platform.identity.api.UnitResponse;
import com.societix.platform.identity.api.UnitUpdateRequest;
import com.societix.platform.identity.domain.UnitLifecycleState;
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

    private static final String UNIT_COLUMNS = "id, unit_label, wing, floor_label, carpet_area_sqft, lifecycle_state";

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
                UnitLifecycleState.valueOf(rs.getString("lifecycle_state")));
    }

}
