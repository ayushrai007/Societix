package com.societix.privacy;

import com.societix.platform.audit.AuditLog;
import java.util.UUID;

/** Example of a separate module auditing a business write in the caller's transaction. */
public record AuditConsumerFixture(AuditLog auditLog) {

    public void recordDeletion(UUID tenantId, UUID operationId, Runnable businessWrite) {
        businessWrite.run();
        auditLog.append(tenantId, AuditLog.Action.DATA_DELETED, operationId);
    }
}
