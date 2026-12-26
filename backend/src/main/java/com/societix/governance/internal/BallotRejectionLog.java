package com.societix.governance.internal;

import com.societix.governance.data.ResolutionRepository;
import com.societix.governance.domain.BallotRejection;
import com.societix.governance.domain.VoteException;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.domain.TenantSql;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Logs a refused cast (SOC-162) in its own transaction, because the cast's transaction rolls back. The
 * row and its {@code VOTE_REJECTED} audit entry name who tried, the resolution and why, never a choice.
 */
@Service
public class BallotRejectionLog {

    private final TenantSql tenantSql;
    private final ResolutionRepository resolutions;
    private final AuditLog auditLog;

    public BallotRejectionLog(TenantSql tenantSql, ResolutionRepository resolutions, AuditLog auditLog) {
        this.tenantSql = tenantSql;
        this.resolutions = resolutions;
        this.auditLog = auditLog;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(UUID tenantId, UUID identityId, VoteException.Rejected rejected) {
        tenantSql.setTenant(tenantId);
        UUID id = UUID.randomUUID();
        resolutions.insertRejection(tenantId, new BallotRejection(id, rejected.resolutionId(), identityId,
                rejected.membershipId(), rejected.requestedUnitId(), rejected.reason(), null));
        auditLog.append(tenantId, AuditLog.Action.VOTE_REJECTED, id, ResolutionService.RESOURCE_TYPE,
                rejected.resolutionId());
    }
}
