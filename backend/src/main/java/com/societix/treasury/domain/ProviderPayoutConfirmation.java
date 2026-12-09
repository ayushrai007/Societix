package com.societix.treasury.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * A payment-aggregator result saying the money for one payout reached the vendor.
 *
 * <p>Only a payment-aggregator adapter may build this, and only after it has verified the provider
 * webhook signature (ADR-0003). No such adapter is wired yet.
 *
 * @param payoutId the Societix payout the provider transfer belongs to
 * @param providerReference the provider's payout or bank transfer reference (for example the UTR)
 * @param providerEventId the provider's webhook event ID, used to deduplicate redeliveries
 * @param amountMinor the amount the provider reports as paid, in paise
 */
public record ProviderPayoutConfirmation(
        UUID payoutId, String providerReference, String providerEventId, long amountMinor) {

    private static final int MAX_LENGTH = 200;

    public ProviderPayoutConfirmation {
        Objects.requireNonNull(payoutId, "payoutId must not be null");
        providerReference = text(providerReference, "providerReference");
        providerEventId = text(providerEventId, "providerEventId");
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
    }

    private static String text(String value, String name) {
        if (value == null || value.isBlank() || value.trim().length() > MAX_LENGTH) {
            throw new IllegalArgumentException(name + " must contain between 1 and 200 characters");
        }
        return value.trim();
    }
}
