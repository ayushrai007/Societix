package com.societix.platform.identity.internal;

import com.societix.platform.identity.resident.ResidentDirectory;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class JdbcResidentDirectory implements ResidentDirectory {
    private final JdbcTemplate jdbc;

    JdbcResidentDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isApprovedResident(UUID tenantId, UUID identityId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM society_membership
                    WHERE tenant_id = ? AND identity_id = ? AND status = 'APPROVED' AND membership_type = 'RESIDENT')
                """, Boolean.class, tenantId, identityId));
    }
}
