package com.societix.treasury.api;

import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheet;
import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheetLine;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;

public record BalanceSheetResponse(
        String statement,
        LocalDate from,
        LocalDate to,
        List<BalanceSheetLineResponse> assets,
        List<BalanceSheetLineResponse> liabilities,
        List<BalanceSheetLineResponse> equity,
        BigInteger totalAssetsMinor,
        BigInteger totalLiabilitiesMinor,
        BigInteger totalEquityMinor,
        BigInteger totalLiabilitiesAndEquityMinor,
        boolean balanced,
        BalanceSheetResponse previousYear) {

    /** The balance sheet, with the same dates a year earlier as {@code previousYear}. */
    static BalanceSheetResponse from(BalanceSheet statement, BalanceSheet previousYear) {
        return new BalanceSheetResponse(
                "BALANCE_SHEET",
                statement.from(),
                statement.to(),
                statement.assets().stream().map(BalanceSheetLineResponse::from).toList(),
                statement.liabilities().stream().map(BalanceSheetLineResponse::from).toList(),
                statement.equity().stream().map(BalanceSheetLineResponse::from).toList(),
                statement.totalAssetsMinor(),
                statement.totalLiabilitiesMinor(),
                statement.totalEquityMinor(),
                statement.totalLiabilitiesAndEquityMinor(),
                true,
                previousYear == null ? null : from(previousYear, null));
    }

    public record BalanceSheetLineResponse(
            String code,
            String name,
            String type,
            BigInteger openingBalanceMinor,
            BigInteger movementMinor,
            BigInteger closingBalanceMinor) {

        static BalanceSheetLineResponse from(BalanceSheetLine line) {
            return new BalanceSheetLineResponse(
                    line.code(),
                    line.name(),
                    line.type().name(),
                    line.openingBalanceMinor(),
                    line.movementMinor(),
                    line.closingBalanceMinor());
        }
    }
}
