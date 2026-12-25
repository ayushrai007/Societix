package com.societix.treasury.api;

import com.societix.treasury.internal.VendorService.VendorDetails;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** Request bodies of the vendor-master endpoints (SOC-112). */
final class VendorRequests {

    private VendorRequests() {}

    record CreateVendor(
            @NotBlank @Size(max = 200) String legalName,
            @Size(max = 120) String displayName,
            String gstin,
            String pan,
            String tdsSectionDefault,
            String msmeUdyam,
            @NotBlank String category,
            Long payableAccountId) {

        VendorDetails details() {
            return new VendorDetails(
                    legalName, displayName, gstin, pan, tdsSectionDefault, msmeUdyam, category, payableAccountId);
        }
    }

    /** A partial update: a field that is absent or null keeps its value. */
    record UpdateVendor(
            @NotNull @PositiveOrZero Long expectedVersion,
            @Size(max = 200) String legalName,
            @Size(max = 120) String displayName,
            String gstin,
            String pan,
            String tdsSectionDefault,
            String msmeUdyam,
            String category,
            Long payableAccountId) {

        VendorDetails details() {
            return new VendorDetails(
                    legalName, displayName, gstin, pan, tdsSectionDefault, msmeUdyam, category, payableAccountId);
        }
    }

    record DeactivateVendor(@NotNull @PositiveOrZero Long expectedVersion) {}

    record ProposeBankRevision(
            @NotBlank String accountNumber, @NotBlank String ifsc, @NotBlank String beneficiaryName) {}
}
