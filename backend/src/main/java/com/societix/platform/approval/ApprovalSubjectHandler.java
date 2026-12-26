package com.societix.platform.approval;

import java.util.UUID;

/**
 * Lets the module that owns a subject type apply a decision made through the approvals inbox with its
 * own rules (locks, snapshots, events). The handler must record the decision through
 * {@link ApprovalEngine#record}. Subject types without a handler are recorded by the engine directly.
 */
public interface ApprovalSubjectHandler {

    String subjectType();

    void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason);
}
