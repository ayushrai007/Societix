package com.societix.treasury.domain;

import com.societix.platform.society.domain.AccountingPeriodMode;
import java.time.LocalDate;

/** What a maker asks for. Each kind has its own fields and rejects the others. */
public record PeriodChange(
        PeriodRequestKind kind, AccountingPeriodMode mode, Long periodId, LocalDate startsOn, LocalDate endsOn) {

    public PeriodChange {
        boolean valid = switch (kind) {
            case MODE_CHANGE -> mode != null && periodId == null && startsOn == null && endsOn == null;
            case MANUAL_CREATE -> mode == null && periodId == null && startsOn != null && endsOn != null;
            case MANUAL_EDIT -> mode == null && periodId != null && startsOn == null && endsOn != null;
        };
        if (!valid) {
            throw new AccountingPeriodRequestException(switch (kind) {
                case MODE_CHANGE -> "A MODE_CHANGE request needs mode and no other fields";
                case MANUAL_CREATE -> "A MANUAL_CREATE request needs startsOn and endsOn and no other fields";
                case MANUAL_EDIT -> "A MANUAL_EDIT request needs periodId and endsOn and no other fields";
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
