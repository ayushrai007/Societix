package com.societix.migration.imports;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalLevelSpec;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalSubjectHandler;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Sign-off on accepting a mismatched verification run (SOC-202, decided 2026-12-26) through the SOC-114
 * approval engine. The treasurer who asks for the acceptance is the round's maker, and their request is
 * their own sign-off; the society's policy for {@value #SUBJECT_TYPE} says who else must sign off. The
 * default policy has no levels, so the treasurer alone accepts, as before. A decision from the approvals
 * inbox runs through {@link ImportVerificationService#decideAcceptance}, which takes the import's locks.
 */
@Component
class VerificationSignOffHandler implements ApprovalSubjectHandler {

    static final String SUBJECT_TYPE = "IMPORT_VERIFICATION_ACCEPTANCE";

    private final ImportVerificationService verifications;

    VerificationSignOffHandler(ImportVerificationService verifications) {
        this.verifications = verifications;
    }

    @Override
    public String subjectType() {
        return SUBJECT_TYPE;
    }

    @Override
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        verifications.decideAcceptance(tenantId, round, deciderId, decision, reason);
    }

    /** No one else: the requesting treasurer accepts alone. */
    @Override
    public List<ApprovalLevelSpec> defaultLevels() {
        return List.of();
    }

    @Override
    public boolean hasAmount() {
        return false;
    }
}
