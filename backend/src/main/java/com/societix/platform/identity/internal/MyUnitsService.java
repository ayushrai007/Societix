package com.societix.platform.identity.internal;

import com.societix.platform.authorization.UnitAccess;
import com.societix.platform.authorization.UnitAccessPolicy;
import com.societix.platform.identity.domain.TenantSql;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The signed-in member's own units, through {@link UnitAccessPolicy} (SOC-19). */
@Service
public class MyUnitsService {

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;
    private final UnitAccessPolicy policy;

    public MyUnitsService(JdbcTemplate jdbcTemplate, TenantSql tenantSql, UnitAccessPolicy policy) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
        this.policy = policy;
    }

    @Transactional(readOnly = true)
    public List<UnitAccess> myUnits(UUID tenantId, UUID identityId) {
        return policy.units(tenantId, membershipId(tenantId, identityId), UnitAccessPolicy.today());
    }

    @Transactional(readOnly = true)
    public UnitAccess myUnit(UUID tenantId, UUID identityId, UUID unitId) {
        return policy.require(tenantId, membershipId(tenantId, identityId), unitId, null);
    }

    private UUID membershipId(UUID tenantId, UUID identityId) {
        tenantSql.setTenant(tenantId);
        return jdbcTemplate.queryForList(
                        "SELECT id FROM society_membership WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED'",
                        UUID.class,
                        tenantId,
                        identityId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society unit was not found"));
    }
}
