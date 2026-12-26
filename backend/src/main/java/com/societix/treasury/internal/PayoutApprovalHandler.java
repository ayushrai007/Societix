package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalSubjectHandler;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.VendorPayout;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * A decision on a payout round from the approvals inbox runs through the payout's own approve and
 * reject, so the bank-account snapshot, the payout history and the outbox events stay as in SOC-106
 * and SOC-111.
 */
@Component
class PayoutApprovalHandler implements ApprovalSubjectHandler {

    private final PayoutService payoutService;
    private final PayoutLifecycleService lifecycle;
    private final VendorPayoutRepository payouts;

    PayoutApprovalHandler(PayoutService payoutService, PayoutLifecycleService lifecycle, VendorPayoutRepository payouts) {
        this.payoutService = payoutService;
        this.lifecycle = lifecycle;
        this.payouts = payouts;
    }

    @Override
    public String subjectType() {
        return PayoutApprovals.SUBJECT_TYPE;
    }

    @Override
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        VendorPayout payout = payouts.findById(round.subjectId()).orElseThrow(PayoutNotFoundException::new);
        String key = "approval-round:" + round.id() + ":" + deciderId;
        if (decision == ApprovalDecisionType.APPROVE) {
            payoutService.approve(tenantId, deciderId, payout.id(), payout.version(), key);
        } else {
            lifecycle.reject(tenantId, deciderId, payout.id(), payout.version(), reason, key);
        }
    }
}
