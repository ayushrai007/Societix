package com.societix.treasury.api;

import com.societix.treasury.internal.AccountingPeriodService;
import java.time.LocalDate;
import java.util.List;

/** {@code nextCursor} is null on the last page; otherwise pass it back as {@code cursor}. */
public record AccountingPeriodPageResponse(List<AccountingPeriodResponse> items, LocalDate nextCursor) {

    static AccountingPeriodPageResponse from(AccountingPeriodService.Page page) {
        return new AccountingPeriodPageResponse(
                page.items().stream().map(AccountingPeriodResponse::from).toList(), page.nextCursor());
    }
}
