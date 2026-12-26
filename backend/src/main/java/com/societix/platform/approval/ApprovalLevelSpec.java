package com.societix.platform.approval;

/**
 * One level of a policy. A {@code null} threshold applies to every amount; otherwise the level applies
 * only to amounts strictly above it.
 */
public record ApprovalLevelSpec(Long thresholdMinor, int requiredApprovals) {}
