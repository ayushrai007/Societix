package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalSubjectHandler;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** A decision on a purchase order's round from the approvals inbox runs through the order's own rules. */
@Component
class PurchaseOrderApprovalHandler implements ApprovalSubjectHandler {

    private final PurchaseOrderService orders;

    PurchaseOrderApprovalHandler(PurchaseOrderService orders) {
        this.orders = orders;
    }

    @Override
    public String subjectType() {
        return PurchaseOrderService.SUBJECT_TYPE;
    }

    @Override
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        orders.decide(tenantId, round, deciderId, decision, reason);
    }
}
