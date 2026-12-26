package com.societix.platform.approval;

import java.util.List;
import java.util.UUID;

/** A stored policy version with its levels in order. */
public record ApprovalPolicyView(UUID id, String subjectType, int version, List<ApprovalLevelSpec> levels) {}
