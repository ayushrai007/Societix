package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalRound;
import com.societix.treasury.domain.VendorPayout;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Payout approval through the SOC-114 engine. The round's subject is the payout's request fields and
 * its amount is the net amount paid to the vendor, so a policy threshold compares against what leaves
 * the bank. Without a payout policy the engine's default (one approval by someone other than the
 * maker) is the SOC-106 rule.
 */
@Component
class PayoutApprovals {

    static final String SUBJECT_TYPE = "PAYOUT";

    private final ApprovalEngine engine;

    PayoutApprovals(ApprovalEngine engine) {
        this.engine = engine;
    }

    /** The payout's pending round, opened on request or, for a payout that went back to requested, again. */
    ApprovalRound open(VendorPayout payout) {
        return engine.open(payout.tenantId(), SUBJECT_TYPE, payout.id(), digest(payout), payout.netAmountMinor(),
                payout.makerId());
    }

    ApprovalRound approve(VendorPayout payout, UUID checkerId) {
        return engine.record(payout.tenantId(), open(payout).id(), checkerId, ApprovalDecisionType.APPROVE, null);
    }

    ApprovalRound reject(VendorPayout payout, UUID checkerId, String reason) {
        return engine.record(payout.tenantId(), open(payout).id(), checkerId, ApprovalDecisionType.REJECT, reason);
    }

    void close(VendorPayout payout) {
        engine.close(payout.tenantId(), SUBJECT_TYPE, payout.id());
    }

    static String digest(VendorPayout payout) {
        String fields = String.join("|", payout.vendorId().toString(), payout.payoutDate().toString(),
                Long.toString(payout.baseAmountMinor()), Long.toString(payout.gstInputTaxMinor()),
                Long.toString(payout.tdsWithheldMinor()), payout.makerId().toString());
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(fields.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
