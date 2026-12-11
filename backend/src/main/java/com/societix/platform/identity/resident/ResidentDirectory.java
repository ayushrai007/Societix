package com.societix.platform.identity.resident;

import java.util.UUID;

public interface ResidentDirectory {
    /** Uses the caller's existing tenant transaction. */
    boolean isApprovedResident(UUID tenantId, UUID identityId);
}
