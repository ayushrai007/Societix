package com.societix.platform.approval;

import com.societix.platform.identity.domain.Role;
import java.util.UUID;

/**
 * One level of a policy. A {@code null} threshold applies to every amount; otherwise the level applies
 * only to amounts strictly above it. {@code approverRole} limits who may approve at this level to holders
 * of that committee role, and {@code approverUserId} to that one person; with neither, any committee
 * decider may (SOC-114's rule). A level names at most one of them.
 */
public record ApprovalLevelSpec(Long thresholdMinor, int requiredApprovals, Role approverRole, UUID approverUserId) {

    /** A level that any committee decider may approve. */
    public ApprovalLevelSpec(Long thresholdMinor, int requiredApprovals) {
        this(thresholdMinor, requiredApprovals, null, null);
    }
}
