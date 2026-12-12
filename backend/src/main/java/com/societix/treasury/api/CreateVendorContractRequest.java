package com.societix.treasury.api;

import com.societix.treasury.domain.RenewalType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/** A vendor contract to record. The value is in minor units (paise). */
public record CreateVendorContractRequest(
        @NotBlank @Size(max = 200) String vendorReference,
        @NotBlank @Size(max = 200) String vendorName,
        @NotBlank @Size(max = 2000) String scope,
        @NotNull @PositiveOrZero Long contractValueMinor,
        @NotNull LocalDate startsOn,
        LocalDate endsOn,
        @NotNull RenewalType renewalType,
        @Min(0) @Max(365) Integer renewalNoticeDays,
        @Size(max = 500) String documentReference) {}
