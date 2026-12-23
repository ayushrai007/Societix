package com.societix.governance.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class HandoverPackAssemblerTest {

    @Test
    void financialReportsPointAtTheStatementsForTheOutgoingTerm() {
        var reports = HandoverPackAssembler.FinancialReportLinks.forPeriod(
                LocalDate.parse("2025-04-01"), LocalDate.parse("2026-12-12"));

        assertThat(reports.trialBalance()).isEqualTo("/api/v1/ledger/trial-balance?from=2025-04-01&to=2026-12-12");
        assertThat(reports.profitAndLoss()).isEqualTo("/api/v1/ledger/reports/pnl?from=2025-04-01&to=2026-12-12");
        assertThat(reports.balanceSheet())
                .isEqualTo("/api/v1/ledger/reports/balance-sheet?from=2025-04-01&to=2026-12-12");
    }

    @Test
    void aTermStartingAfterTheGenerationDateNeverProducesAnInvertedRange() {
        var reports = HandoverPackAssembler.FinancialReportLinks.forPeriod(
                LocalDate.parse("2027-01-01"), LocalDate.parse("2026-12-12"));

        assertThat(reports.from()).isEqualTo(reports.to());
    }
}
