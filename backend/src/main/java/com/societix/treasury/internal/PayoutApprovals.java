package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.treasury.data.VendorBankRevisionRepository;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.VendorBankRevision;
import com.societix.treasury.domain.VendorPayout;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Payout approval through the SOC-114 engine. The round's subject is the payout's request fields and
 * the vendor's current approved bank account (SOC-112), and its amount is the net amount paid to the
 * vendor, so a policy threshold compares against what leaves the bank. A bank-account change gives
 * the payout a new subject, so approvals given for the earlier account never count towards the new
 * one: the pending round is superseded and approval starts again. Without a payout policy the
 * engine's default (one approval by someone other than the maker) is the SOC-106 rule.
 */
@Component
class PayoutApprovals {

    static final String SUBJECT_TYPE = "PAYOUT";

    /** What an Idempotency-Key already did on the payout's rounds. */
    enum KeyedDecision {
        /** The key recorded no decision of this checker. */
        NONE,
        /** The key recorded a decision that still counts: a retry replays it. */
        STANDS,
        /** The key recorded a decision on a round that a bank-account change superseded or revoked. */
        REVOKED
    }

    private final ApprovalEngine engine;
    private final VendorBankRevisionRepository bankRevisions;

    PayoutApprovals(ApprovalEngine engine, VendorBankRevisionRepository bankRevisions) {
        this.engine = engine;
        this.bankRevisions = bankRevisions;
    }

    /**
     * The payout's pending round for the vendor's current bank account, opened on request or, for a
     * payout that went back to requested or whose vendor changed bank account, again.
     */
    ApprovalRound open(VendorPayout payout) {
        return engine.open(payout.tenantId(), SUBJECT_TYPE, payout.id(), digest(payout, currentBankRevision(payout)),
                payout.netAmountMinor(), payout.makerId());
    }

    ApprovalRound approve(VendorPayout payout, UUID checkerId, String idempotencyKey) {
        return engine.record(payout.tenantId(), open(payout).id(), checkerId, ApprovalDecisionType.APPROVE, null,
                idempotencyKey);
    }

    ApprovalRound reject(VendorPayout payout, UUID checkerId, String reason) {
        return engine.record(payout.tenantId(), open(payout).id(), checkerId, ApprovalDecisionType.REJECT, reason);
    }

    void close(VendorPayout payout) {
        engine.close(payout.tenantId(), SUBJECT_TYPE, payout.id());
    }

    /**
     * Whether this checker's decision under this key still counts. While the payout is requested it
     * counts if it sits on the pending round for the vendor's current bank account; once the payout is
     * approved, if it sits on the round that approved it.
     */
    KeyedDecision keyed(VendorPayout payout, UUID checkerId, String idempotencyKey) {
        Optional<ApprovalRound> keyed =
                engine.decidedWithKey(payout.tenantId(), SUBJECT_TYPE, payout.id(), checkerId, idempotencyKey);
        if (keyed.isEmpty()) {
            return KeyedDecision.NONE;
        }
        ApprovalRound round = keyed.get();
        boolean stands;
        if (payout.status() == PayoutStatus.REQUESTED) {
            stands = round.status() == ApprovalRoundStatus.PENDING
                    && round.subjectDigest().equals(digest(payout, currentBankRevision(payout)));
        } else if (round.status() == ApprovalRoundStatus.APPROVED) {
            stands = engine.latest(payout.tenantId(), SUBJECT_TYPE, payout.id())
                    .map(latest -> latest.id().equals(round.id()))
                    .orElse(false);
        } else {
            // The round ended another way (a rejection or a cancellation); the payout's own state answers.
            return KeyedDecision.NONE;
        }
        return stands ? KeyedDecision.STANDS : KeyedDecision.REVOKED;
    }

    private UUID currentBankRevision(VendorPayout payout) {
        return bankRevisions.findCurrent(payout.vendorId()).map(VendorBankRevision::id).orElse(null);
    }

    static String digest(VendorPayout payout, UUID bankRevisionId) {
        String fields = String.join("|", payout.vendorId().toString(), payout.payoutDate().toString(),
                Long.toString(payout.baseAmountMinor()), Long.toString(payout.gstInputTaxMinor()),
                Long.toString(payout.tdsWithheldMinor()), payout.makerId().toString(),
                bankRevisionId == null ? "no-bank-account" : bankRevisionId.toString());
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(fields.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
