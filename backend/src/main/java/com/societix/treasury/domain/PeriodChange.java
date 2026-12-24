package com.societix.treasury.domain;

import com.societix.platform.society.domain.AccountingPeriodMode;
import java.time.LocalDate;

/** What a maker asks for. Each kind has its own fields and rejects the others. */
public record PeriodChange(
        PeriodRequestKind kind,
        AccountingPeriodMode mode,
        Long periodId,
        LocalDate startsOn,
        LocalDate endsOn,
        LocalDate financialYearStart) {

    public PeriodChange {
        boolean needsMode = kind == PeriodRequestKind.MODE_CHANGE;
        boolean needsPeriod = kind == PeriodRequestKind.MANUAL_EDIT || kind == PeriodRequestKind.REOPEN;
        boolean needsStart = kind == PeriodRequestKind.MANUAL_CREATE;
        boolean needsEnd = kind == PeriodRequestKind.MANUAL_CREATE || kind == PeriodRequestKind.MANUAL_EDIT;
        boolean needsYear = kind == PeriodRequestKind.FINANCIAL_YEAR_CLOSE;
        if ((mode != null) != needsMode
                || (periodId != null) != needsPeriod
                || (startsOn != null) != needsStart
                || (endsOn != null) != needsEnd
                || (financialYearStart != null) != needsYear) {
            throw new AccountingPeriodRequestException(switch (kind) {
                case MODE_CHANGE -> "A MODE_CHANGE request needs mode and no other fields";
                case MANUAL_CREATE -> "A MANUAL_CREATE request needs startsOn and endsOn and no other fields";
                case MANUAL_EDIT -> "A MANUAL_EDIT request needs periodId and endsOn and no other fields";
                case REOPEN -> "A REOPEN request needs periodId and reason and no other fields";
                case FINANCIAL_YEAR_CLOSE ->
                    "A FINANCIAL_YEAR_CLOSE request needs financialYear and no other fields";
            });
        }
        if (kind == PeriodRequestKind.MANUAL_CREATE) {
            if (endsOn.isBefore(startsOn)) {
                throw new AccountingPeriodRequestException("endsOn must be on or after startsOn");
            }
            if (!AccountingCalendar.withinOneFinancialYear(startsOn, endsOn)) {
                throw new AccountingPeriodRequestException(
                        "An accounting period must lie inside one financial year (1 April to 31 March)");
            }
        }
    }
}
