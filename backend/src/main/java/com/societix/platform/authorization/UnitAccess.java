package com.societix.platform.authorization;

import java.util.Set;
import java.util.UUID;

/** What a member may do with one unit on a date, and why (SOC-19). */
public record UnitAccess(UUID unitId, String unitLabel, Set<UnitRelationshipKind> relationships, Set<UnitPurpose> purposes) {

    public boolean allows(UnitPurpose purpose) {
        return purposes.contains(purpose);
    }
}
