package com.societix.treasury.api;

import com.societix.treasury.domain.LedgerVoucher;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import com.societix.treasury.api.PostLedgerAdjustmentRequest.Line;
import java.util.List;

/** Request bodies of the voucher endpoints (SOC-109). */
final class LedgerVoucherRequests {

    private LedgerVoucherRequests() {}

    record Create(
            @NotNull LedgerVoucher.Type type,
            @NotNull LocalDate date,
            @NotBlank @Size(max = 500) String narration,
            @NotNull @Size(min = 2, max = 100) List<@NotNull @Valid Line> lines) {}

    record Reversal(@NotNull LocalDate date, @Size(max = 500) String narration) {}

    record Reject(@NotBlank @Size(max = 500) String reason) {}
}
