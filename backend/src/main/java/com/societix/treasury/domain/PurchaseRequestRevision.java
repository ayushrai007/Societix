package com.societix.treasury.domain;

import java.time.Instant;
import java.util.UUID;

/** The terms of a purchase request frozen at one submission, and how its approval round ended. */
public record PurchaseRequestRevision(
        UUID id,
        UUID requestId,
        int revision,
        String termsJson,
        String termsDigest,
        long amountMinor,
        UUID selectedQuotationId,
        int quotationCount,
        int minQuotations,
        long minQuotationsSettingVersion,
        UUID submittedBy,
        Instant submittedAt,
        UUID approvalRoundId,
        UUID policyId,
        int policyVersion,
        Outcome outcome,
        UUID decidedBy,
        Instant decidedAt,
        String decisionReason) {

    public enum Outcome {
        PENDING,
        APPROVED,
        REJECTED,
        CANCELLED
    }
}
