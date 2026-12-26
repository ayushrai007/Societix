/**
 * Reusable approval chains (SOC-114): versioned policies with levels, thresholds and required
 * approvals, rounds that pin the policy version they opened under, and decisions against a round
 * version. Modules open rounds through {@link com.societix.platform.approval.ApprovalEngine} and
 * register an {@link com.societix.platform.approval.ApprovalSubjectHandler} so a decision made in
 * the approvals inbox runs through their own rules.
 */
@org.springframework.modulith.NamedInterface("approval")
package com.societix.platform.approval;
