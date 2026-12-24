package com.societix.treasury.domain;

import com.societix.platform.society.domain.AccountingPeriodMode;
import java.time.LocalDate;

/**
 * A society's period mode now and after the periods that already exist.
 *
 * @param nextChangeFrom the first financial year without periods, so the earliest year a mode change
 *     can apply to; {@code null} while the latest manual period ends before 31 March
 */
public record AccountingPeriodPolicy(
        LocalDate financialYearStart,
        AccountingPeriodMode mode,
        LocalDate nextChangeFrom,
        AccountingPeriodMode nextMode) {}
