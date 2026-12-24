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
    private static final UUID VENDOR = UUID.fromString("40000000-0000-0000-0000-000000000001");
    private static final UUID BANK_REVISION = UUID.fromString("50000000-0000-0000-0000-000000000001");
    private static final Instant NOW = Instant.parse("2026-11-23T10:00:00Z");

    @Test
    void shouldRejectPayoutWhenMakerEqualsChecker() {
        VendorPayout payout = requested();

        assertThatThrownBy(() -> payout.approve(MAKER, BANK_REVISION, NOW.plusSeconds(1)))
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

        assertThatThrownBy(() -> payout.submit(NOW.plusSeconds(1)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("unapproved");
    }

    @Test
    void shouldRequireProviderSubmissionBeforeExecution() {
        VendorPayout approved = requested().approve(CHECKER, BANK_REVISION, NOW.plusSeconds(1));

        assertThatThrownBy(() -> approved.execute(UUID.randomUUID(), "UTR-1", NOW.plusSeconds(2)))
                .isInstanceOf(PayoutConflictException.class)
                .hasMessageContaining("submitted");
    }

    @Test
    void shouldAdvanceThroughApprovedSubmittedAndExecutedStates() {
        VendorPayout approved = requested().approve(CHECKER, BANK_REVISION, NOW.plusSeconds(1));
        VendorPayout submitted = approved.submit(NOW.plusSeconds(2));
        UUID transactionId = UUID.randomUUID();

        VendorPayout executed = submitted.execute(transactionId, "UTR-1", NOW.plusSeconds(3));

        assertThat(approved.status()).isEqualTo(PayoutStatus.APPROVED);
        assertThat(submitted.status()).isEqualTo(PayoutStatus.SUBMITTED);
        assertThat(submitted.ledgerTransactionId()).isNull();
        assertThat(submitted.executedAt()).isNull();
        assertThat(executed.status()).isEqualTo(PayoutStatus.EXECUTED);
        assertThat(executed.checkerId()).isEqualTo(CHECKER);
        assertThat(approved.vendorBankRevisionId()).isEqualTo(BANK_REVISION);
        assertThat(executed.vendorBankRevisionId()).isEqualTo(BANK_REVISION);
        assertThat(executed.providerReference()).isEqualTo("UTR-1");
        assertThat(executed.ledgerTransactionId()).isEqualTo(transactionId);
    }

    @Test
    void shouldRejectIncompleteProviderConfirmation() {
        UUID payoutId = UUID.randomUUID();

        assertThatThrownBy(() -> new ProviderPayoutConfirmation(payoutId, " ", "event-1", 116_000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProviderPayoutConfirmation(payoutId, "UTR-1", null, 116_000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProviderPayoutConfirmation(payoutId, "UTR-1", "event-1", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private VendorPayout requested() {
        return VendorPayout.request(
                UUID.randomUUID(),
                TENANT,
                VENDOR,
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
