package com.societix.migration.source;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** SOC-200 rule 3: which source ledger carries the earlier years' surplus. */
class ProfitAndLossLedgerTest {

    @Test
    void recognisesTallysNamesInTheirUsualSpellings() {
        assertThat(ProfitAndLossLedger.is("Profit & Loss A/c", null)).isTrue();
        assertThat(ProfitAndLossLedger.is("PROFIT AND LOSS ACCOUNT", null)).isTrue();
        assertThat(ProfitAndLossLedger.is("Income & Expenditure A/c", null)).isTrue();
        assertThat(ProfitAndLossLedger.is("Income and Expenditure", null)).isTrue();
        assertThat(ProfitAndLossLedger.is("Income-and-Expenditure Ac", null)).isTrue();
    }

    @Test
    void leavesOtherLedgersAndPrefersTheReservedName() {
        assertThat(ProfitAndLossLedger.is("Maintenance Income", null)).isFalse();
        assertThat(ProfitAndLossLedger.is("Retained Earnings", null)).isFalse();
        assertThat(ProfitAndLossLedger.is("Profit & Loss on Sale of Assets", null)).isFalse();
        assertThat(ProfitAndLossLedger.is(null, null)).isFalse();
        // A renamed reserved ledger is still the Profit & Loss ledger; another reserved ledger is not.
        assertThat(ProfitAndLossLedger.is("General Surplus", "Profit & Loss A/c")).isTrue();
        assertThat(ProfitAndLossLedger.is("Profit & Loss A/c", "Cash")).isFalse();
    }
}
