package com.societix.treasury.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class VendorPayoutTest {

    private static final UUID TENANT = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID MAKER = UUID.fromString("20000000-0000-0000-0000-000000000001");
    private static final UUID CHECKER = UUID.fromString("30000000-0000-0000-0000-000000000001");
    private static final Instant NOW = Instant.parse("2026-11-23T10:00:00Z");

    @Test
    void shouldRejectPayoutWhenMakerEqualsChecker() {
        VendorPayout payout = requested();

        assertThatThrownBy(() -> payout.approve(MAKER, NOW.plusSeconds(1)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("differ");
    }

    @Test
    void shouldRecordTdsGstAndDeriveNetAmount() {
        VendorPayout payout = requested();

        assertThat(payout.baseAmountMinor()).isEqualTo(100_000);
        assertThat(payout.gstInputTaxMinor()).isEqualTo(18_000);
        assertThat(payout.tdsWithheldMinor()).isEqualTo(2_000);
        assertThat(payout.netAmountMinor()).isEqualTo(116_000);
    }

    @Test
    void shouldRejectExecutionBeforeApproval() {
        VendorPayout payout = requested();

        assertThatThrownBy(() -> payout.execute(UUID.randomUUID(), NOW.plusSeconds(1)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("approved");
    }

    @Test
    void shouldAdvanceThroughApprovedAndExecutedStates() {
        VendorPayout approved = requested().approve(CHECKER, NOW.plusSeconds(1));
        UUID transactionId = UUID.randomUUID();

        VendorPayout executed = approved.execute(transactionId, NOW.plusSeconds(2));

        assertThat(approved.status()).isEqualTo(PayoutStatus.APPROVED);
        assertThat(executed.status()).isEqualTo(PayoutStatus.EXECUTED);
        assertThat(executed.checkerId()).isEqualTo(CHECKER);
        assertThat(executed.ledgerTransactionId()).isEqualTo(transactionId);
    }

    private VendorPayout requested() {
        return VendorPayout.request(
                UUID.randomUUID(),
                TENANT,
                "vendor-42",
                LocalDate.of(2026, 11, 23),
                100_000,
                18_000,
                2_000,
                MAKER,
                "request-1",
                NOW);
    }
}
