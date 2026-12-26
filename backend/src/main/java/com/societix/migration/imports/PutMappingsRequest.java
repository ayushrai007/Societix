package com.societix.migration.imports;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/** The job's whole ledger mapping. A source ledger not listed is unmapped. */
public record PutMappingsRequest(
        @NotNull @PositiveOrZero Long expectedVersion,
        @NotNull @Size(max = 10_000) List<@Valid @NotNull Item> mappings) {

    public record Item(
            @NotNull @Size(max = 500) String sourceLedger,
            @NotNull MappingTarget targetKind,
            @NotNull @Size(min = 1, max = 64) String accountCode,
            UUID unitId,
            @Size(max = 200) String billHead) {

        HistoryImportService.Mapping toMapping() {
            return new HistoryImportService.Mapping(sourceLedger, targetKind, accountCode, unitId, billHead);
        }
    }
}
