package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalSubjectHandler;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** A decision on a purchase request's round from the approvals inbox runs through the request's own rules. */
@Component
class PurchaseRequestApprovalHandler implements ApprovalSubjectHandler {

    private final PurchaseRequestService requests;

    PurchaseRequestApprovalHandler(PurchaseRequestService requests) {
        this.requests = requests;
    }

    @Override
    public String subjectType() {
        return PurchaseRequestService.SUBJECT_TYPE;
    }

    @Override
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        requests.decide(tenantId, round, deciderId, decision, reason);
    }
}
