package com.societix.platform.settings.internal;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class SocietySettingService implements SocietySettings {

    private static final String COLUMNS = "key, value::text AS value, version, updated_by, updated_at";

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final JsonMapper jsonMapper;
    private final AuditLog audit;

    SocietySettingService(JdbcTemplate jdbc, TenantSql tenantSql, JsonMapper jsonMapper, AuditLog audit) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.jsonMapper = jsonMapper;
        this.audit = audit;
    }

    @Override
    @Transactional(readOnly = true)
    public Value current(UUID tenantId, SettingKey key) {
        tenantSql.setTenant(tenantId);
        return latest(tenantId, key);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Value> atVersion(UUID tenantId, SettingKey key, long version) {
        tenantSql.setTenant(tenantId);
        if (version == 0) {
            return Optional.of(defaultValue(key));
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM society_setting WHERE tenant_id = ? AND key = ? AND version = ?",
                this::map, tenantId, key.key(), version).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public List<Value> list(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        Map<String, Value> stored = jdbc.query("SELECT DISTINCT ON (key) " + COLUMNS
                        + " FROM society_setting WHERE tenant_id = ? ORDER BY key, version DESC",
                this::map, tenantId).stream().collect(Collectors.toMap(Value::key, Function.identity()));
        return Arrays.stream(SettingKey.values())
                .map(key -> stored.getOrDefault(key.key(), defaultValue(key)))
                .toList();
    }

    @Transactional
    public Value update(UUID tenantId, UUID identityId, SettingKey key, JsonNode value, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        UUID actor = jdbc.query("""
                SELECT id FROM society_membership
                WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED'
                    AND roles @> jsonb_build_array(CAST(? AS text))
                """, (row, index) -> row.getObject("id", UUID.class),
                tenantId, identityId, key.writeRole().name()).stream().findFirst()
                .orElseThrow(() -> new AccessDeniedException("The member cannot change this society setting"));
        key.validate(value);

        // A key may still be at its virtual default, so a row lock alone cannot serialize its first update.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('societix.setting:' || ? || ':' || ?, 0))::text",
                String.class, tenantId.toString(), key.key());
        Value current = latest(tenantId, key);
        if (current.version() != expectedVersion) {
            if (current.version() - 1 == expectedVersion && actor.equals(current.updatedBy())
                    && current.value().equals(value)) {
                return current;
            }
            throw new StaleVersionException("society setting", current.version());
        }
        if (current.value().equals(value)) {
            return current;
        }

        UUID changeId = UUID.randomUUID();
        Value updated = jdbc.queryForObject("""
                INSERT INTO society_setting (tenant_id, key, version, id, value, updated_by)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                RETURNING """ + " " + COLUMNS,
                this::map, tenantId, key.key(), current.version() + 1, changeId,
                jsonMapper.writeValueAsString(value), actor);
        audit.append(tenantId, AuditLog.Action.SOCIETY_SETTING_CHANGED, changeId);
        return updated;
    }

    private Value latest(UUID tenantId, SettingKey key) {
        return jdbc.query("SELECT " + COLUMNS + " FROM society_setting WHERE tenant_id = ? AND key = ?"
                        + " ORDER BY version DESC LIMIT 1", this::map, tenantId, key.key())
                .stream().findFirst().orElseGet(() -> defaultValue(key));
    }

    private static Value defaultValue(SettingKey key) {
        return new Value(key.key(), key.defaultValue(), 0, null, null);
    }

    private Value map(ResultSet row, int index) throws SQLException {
        return new Value(row.getString("key"), jsonMapper.readTree(row.getString("value")),
                row.getLong("version"), row.getObject("updated_by", UUID.class),
                row.getTimestamp("updated_at").toInstant());
    }
}
