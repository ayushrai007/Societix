package com.societix.platform.approval;

import java.util.List;
import java.util.UUID;

/**
 * Lets the module that owns a subject type apply a decision made through the approvals inbox with its
 * own rules (locks, snapshots, events). The handler must record the decision through
 * {@link ApprovalEngine#record}. Subject types without a handler are recorded by the engine directly.
 */
public interface ApprovalSubjectHandler {

    String subjectType();

    void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason);

    /**
     * The policy a society gets for this subject type before it defines one. An empty list means the
     * maker's own request is enough and no round is opened ({@link ApprovalEngine#openIfRequired}); only a
     * subject type whose default is empty may be given an empty policy.
     */
    default List<ApprovalLevelSpec> defaultLevels() {
        return ApprovalEngine.DEFAULT_LEVELS;
    }

    /** Whether rounds of this subject type carry an amount. Without one, levels take no threshold. */
    default boolean hasAmount() {
        return true;
    }
}
