package com.societix.treasury.api;

import com.societix.treasury.domain.BankRevisionStatus;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorBankRevision;
import com.societix.treasury.domain.VendorStatus;
import com.societix.treasury.internal.VendorService.BankApproval;
import com.societix.treasury.internal.VendorService.VendorPage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Response bodies of the vendor-master endpoints. PANs and account numbers are never returned. */
final class VendorResponses {

    private VendorResponses() {}

    record VendorResponse(
            UUID id,
            String legalName,
            String displayName,
            String gstin,
            boolean panOnFile,
            String tdsSectionDefault,
            String msmeUdyam,
            String category,
            VendorStatus status,
            Long payableAccountId,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static VendorResponse from(Vendor vendor) {
            return new VendorResponse(
                    vendor.id(),
                    vendor.legalName(),
                    vendor.displayName(),
                    vendor.gstin(),
                    vendor.panOnFile(),
                    vendor.tdsSectionDefault(),
                    vendor.msmeUdyam(),
                    vendor.category(),
                    vendor.status(),
                    vendor.payableAccountId(),
                    vendor.version(),
                    vendor.createdAt(),
                    vendor.updatedAt());
        }
    }

    record VendorPageResponse(List<VendorResponse> items, int page, int size, long totalElements) {

        static VendorPageResponse from(VendorPage page) {
            return new VendorPageResponse(
                    page.items().stream().map(VendorResponse::from).toList(),
                    page.page(),
                    page.size(),
                    page.totalElements());
        }
    }

    record BankRevisionResponse(
            UUID id,
            UUID vendorId,
            String accountLast4,
            String ifsc,
            String beneficiaryName,
            BankRevisionStatus status,
            boolean current,
            UUID proposedBy,
            Instant proposedAt,
            UUID approvedBy,
            Instant approvedAt,
            Instant validFrom,
            Instant validTo,
            long version) {

        static BankRevisionResponse from(VendorBankRevision revision) {
            return new BankRevisionResponse(
                    revision.id(),
                    revision.vendorId(),
                    revision.accountLast4(),
                    revision.ifsc(),
                    revision.beneficiaryName(),
                    revision.status(),
                    revision.current(),
                    revision.proposedBy(),
                    revision.proposedAt(),
                    revision.approvedBy(),
                    revision.approvedAt(),
                    revision.validFrom(),
                    revision.validTo(),
                    revision.version());
        }
    }

    record BankRevisionList(List<BankRevisionResponse> items) {

        static BankRevisionList from(List<VendorBankRevision> revisions) {
            return new BankRevisionList(revisions.stream().map(BankRevisionResponse::from).toList());
        }
    }

    /** The approved revision and the payouts that went back to REQUESTED and need a new approval. */
    record BankApprovalResponse(BankRevisionResponse revision, List<UUID> reapprovalRequiredPayoutIds) {

        static BankApprovalResponse from(BankApproval approval) {
            return new BankApprovalResponse(
                    BankRevisionResponse.from(approval.revision()), approval.reapprovalRequiredPayoutIds());
        }
    }
}
