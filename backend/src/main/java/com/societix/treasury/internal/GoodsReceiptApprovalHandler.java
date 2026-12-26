package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalSubjectHandler;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** A decision on an over-receipt's round from the approvals inbox runs through the receipt's own rules. */
@Component
class GoodsReceiptApprovalHandler implements ApprovalSubjectHandler {

    private final GoodsReceiptService receipts;

    GoodsReceiptApprovalHandler(GoodsReceiptService receipts) {
        this.receipts = receipts;
    }

    @Override
    public String subjectType() {
        return GoodsReceiptService.SUBJECT_TYPE;
    }

    @Override
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        receipts.decide(tenantId, round, deciderId, decision, reason);
    }
}
