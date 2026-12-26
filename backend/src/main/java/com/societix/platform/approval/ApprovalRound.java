package com.societix.platform.approval;

import java.time.Instant;
import java.util.UUID;

/**
 * One approval round of a subject, pinned to the policy version it opened under. {@code finalLevel}
 * is the last level that applies to the round's amount; the round is approved once that level has its
 * required approvals.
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
        long version,
        Instant openedAt) {}
