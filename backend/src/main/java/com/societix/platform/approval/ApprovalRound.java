package com.societix.platform.approval;

import com.societix.platform.identity.domain.Role;
import java.time.Instant;
import java.util.UUID;

/**
 * One approval round of a subject, pinned to the policy version it opened under. {@code finalLevel}
 * is the last level that applies to the round's amount; the round is approved once that level has its
 * required approvals. {@code approverRole} and {@code approverUserId} are the current level's limits on
 * who may approve, when it has any.
 */
public record ApprovalRound(
        UUID id,
        UUID tenantId,
        String subjectType,
        UUID subjectId,
        String subjectDigest,
        Long amountMinor,
        UUID makerId,
        UUID policyId,
        int policyVersion,
        ApprovalRoundStatus status,
        int currentLevel,
        int finalLevel,
        int requiredApprovals,
        int approvalsAtLevel,
        Role approverRole,
        UUID approverUserId,
        long version,
        Instant openedAt) {}
