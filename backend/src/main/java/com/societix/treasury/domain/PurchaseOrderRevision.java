package com.societix.treasury.domain;

import java.time.Instant;
import java.util.UUID;

/** The terms of a purchase order frozen at one submission, and how its approval round ended. */
public record PurchaseOrderRevision(
        UUID id,
        UUID orderId,
        int revision,
        boolean amendment,
        String termsJson,
        String termsDigest,
        long amountMinor,
        UUID submittedBy,
        Instant submittedAt,
        UUID approvalRoundId,
        UUID policyId,
        int policyVersion,
        PurchaseRequestRevision.Outcome outcome,
        UUID decidedBy,
        Instant decidedAt,
        String decisionReason) {}
