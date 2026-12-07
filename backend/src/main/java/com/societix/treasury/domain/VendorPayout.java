package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

public record VendorPayout(
        UUID id,
        UUID tenantId,
        String vendorReference,
        LocalDate payoutDate,
        long baseAmountMinor,
        long gstInputTaxMinor,
        long tdsWithheldMinor,
        long netAmountMinor,
        PayoutStatus status,
        UUID makerId,
        UUID checkerId,
        UUID ledgerTransactionId,
        String idempotencyKey,
        Instant requestedAt,
        Instant approvedAt,
        Instant submittedAt,
        String providerReference,
        Instant executedAt) {

    public VendorPayout {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(vendorReference, "vendorReference must not be null");
        Objects.requireNonNull(payoutDate, "payoutDate must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(makerId, "makerId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(requestedAt, "requestedAt must not be null");
        if (vendorReference.isBlank() || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Payout reference and idempotency key must not be blank");
        }
        if (baseAmountMinor <= 0 || gstInputTaxMinor < 0 || tdsWithheldMinor < 0) {
            throw new IllegalArgumentException("Payout amounts are invalid");
        }
        if (netAmount(baseAmountMinor, gstInputTaxMinor, tdsWithheldMinor) != netAmountMinor) {
            throw new IllegalArgumentException("Payout net amount is inconsistent");
        }
        validateState(status, makerId, checkerId, ledgerTransactionId, approvedAt, submittedAt, providerReference, executedAt);
    }

    public static VendorPayout request(
            UUID id,
            UUID tenantId,
            String vendorReference,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor,
            UUID makerId,
            String idempotencyKey,
            Instant requestedAt) {
        return new VendorPayout(
                id,
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                netAmount(baseAmountMinor, gstInputTaxMinor, tdsWithheldMinor),
                PayoutStatus.REQUESTED,
                makerId,
                null,
                null,
                idempotencyKey,
                requestedAt,
                null,
                null,
                null,
                null);
    }

    public VendorPayout approve(UUID checker, Instant approved) {
        Objects.requireNonNull(checker, "checker must not be null");
        Objects.requireNonNull(approved, "approved must not be null");
        if (status != PayoutStatus.REQUESTED) {
            throw new PayoutConflictException("Only a requested payout can be approved");
        }
        if (makerId.equals(checker)) {
            throw new PayoutConflictException("The payout checker must differ from the maker");
        }
        return new VendorPayout(
                id,
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                netAmountMinor,
                PayoutStatus.APPROVED,
                makerId,
                checker,
                null,
                idempotencyKey,
                requestedAt,
                approved,
                null,
                null,
                null);
    }

    /** Hands an approved payout to the payment aggregator; no money has moved yet. */
    public VendorPayout submit(Instant submitted) {
        Objects.requireNonNull(submitted, "submitted must not be null");
        if (status != PayoutStatus.APPROVED) {
            throw new PayoutConflictException("An unapproved payout cannot execute");
        }
        return new VendorPayout(
                id,
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                netAmountMinor,
                PayoutStatus.SUBMITTED,
                makerId,
                checkerId,
                null,
                idempotencyKey,
                requestedAt,
                approvedAt,
                submitted,
                null,
                null);
    }

    /** Records verified payment-aggregator success for a submitted payout. */
    public VendorPayout execute(UUID transactionId, String provider, Instant executed) {
        Objects.requireNonNull(transactionId, "transactionId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(executed, "executed must not be null");
        if (status != PayoutStatus.SUBMITTED) {
            throw new PayoutConflictException("Only a submitted payout can be confirmed as executed");
        }
        return new VendorPayout(
                id,
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                netAmountMinor,
                PayoutStatus.EXECUTED,
                makerId,
                checkerId,
                transactionId,
                idempotencyKey,
                requestedAt,
                approvedAt,
                submittedAt,
                provider,
                executed);
    }

    public boolean matchesRequest(
            UUID tenant,
            String reference,
            LocalDate date,
            long base,
            long gst,
            long tds,
            UUID maker) {
        return tenantId.equals(tenant)
                && vendorReference.equals(reference)
                && payoutDate.equals(date)
                && baseAmountMinor == base
                && gstInputTaxMinor == gst
                && tdsWithheldMinor == tds
                && makerId.equals(maker);
    }

    private static long netAmount(long baseAmountMinor, long gstInputTaxMinor, long tdsWithheldMinor) {
        final long gross;
        final long net;
        try {
            gross = Math.addExact(baseAmountMinor, gstInputTaxMinor);
            net = Math.subtractExact(gross, tdsWithheldMinor);
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Payout amounts exceed the supported range", exception);
        }
        if (net <= 0) {
            throw new IllegalArgumentException("TDS must be less than the gross payout amount");
        }
        return net;
    }

    private static void validateState(
            PayoutStatus status,
            UUID maker,
            UUID checker,
            UUID ledgerTransaction,
            Instant approved,
            Instant submitted,
            String provider,
            Instant executed) {
        boolean checked = checker != null && !maker.equals(checker) && approved != null;
        boolean valid = switch (status) {
            case REQUESTED -> checker == null && approved == null && submitted == null
                    && provider == null && ledgerTransaction == null && executed == null;
            case APPROVED -> checked && submitted == null
                    && provider == null && ledgerTransaction == null && executed == null;
            case SUBMITTED -> checked && submitted != null
                    && provider == null && ledgerTransaction == null && executed == null;
            case EXECUTED -> checked && submitted != null
                    && provider != null && !provider.isBlank() && ledgerTransaction != null && executed != null;
        };
        if (!valid) {
            throw new IllegalArgumentException("Payout state is inconsistent");
        }
    }
}
