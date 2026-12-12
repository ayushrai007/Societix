package com.societix.governance.internal;

import com.societix.governance.data.NoticePolicyRepository;
import com.societix.governance.domain.GovernanceRequestException;
import com.societix.governance.domain.NoticePeriod;
import com.societix.governance.domain.NoticePolicy;
import com.societix.platform.identity.domain.TenantSql;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A society's minimum notice period for general meetings. The request path's transaction already
 * carries the verified society (SOC-13); {@link TenantSql#setTenant(UUID)} only confirms it.
 */
@Service
public class NoticePolicyService {

    private final TenantSql tenantSql;
    private final NoticePolicyRepository policies;

    public NoticePolicyService(TenantSql tenantSql, NoticePolicyRepository policies) {
        this.tenantSql = tenantSql;
        this.policies = policies;
    }

    /** The society's confirmed notice period, or empty when none has been confirmed. */
    @Transactional
    public Optional<NoticePolicy> policy(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        return policies.find(tenantId);
    }

    /**
     * Sets the society's notice period. {@code confirmed} records that the Secretary checked the value
     * against the society's state act and bylaws; an unconfirmed value is refused.
     */
    @Transactional
    public NoticePolicy setMinimumNoticeDays(UUID tenantId, UUID actorId, int minimumNoticeDays, boolean confirmed) {
        if (!confirmed) {
            throw new GovernanceRequestException(
                    "confirmed must be true: confirm the period matches the society's state act and bylaws");
        }
        try {
            NoticePeriod.requireValidDays(minimumNoticeDays);
        } catch (IllegalArgumentException exception) {
            throw new GovernanceRequestException(exception.getMessage());
        }
        tenantSql.setTenant(tenantId);
        policies.upsert(tenantId, minimumNoticeDays, actorId);
        return policies.find(tenantId).orElseThrow();
    }
}
