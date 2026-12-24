package com.societix.treasury.api;

import com.societix.treasury.domain.JournalLine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;

public record PostLedgerAdjustmentRequest(
        @NotNull LocalDate date,
        @NotBlank @Size(max = 500) String reason,
        @NotNull @Size(min = 2, max = 100) List<@NotNull @Valid Line> lines) {

    /** Amounts in paise. Give exactly one of {@code debitMinor} and {@code creditMinor}. */
    public record Line(
            @NotBlank @Size(max = 50) String accountCode,
            Long debitMinor,
            Long creditMinor,
            @Size(max = 200) String memo) {

        JournalLine toDomain() {
            return new JournalLine(
                    accountCode,
                    debitMinor == null ? 0 : debitMinor,
                    creditMinor == null ? 0 : creditMinor,
                    memo == null || memo.isBlank() ? null : memo.trim());
        }
    }
}
