package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.PayoutLedgerRepository;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.domain.VendorPayout;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Maker-checker vendor payouts.
 *
 * <p>Request-driven paths ({@link #request}, {@link #approve}, {@link #submitForExecution}) run in a
 * transaction that already carries the request's verified society as {@code app.tenant_id}
 * (SOC-13); {@link TenantSql#setTenant(UUID)} only confirms it and refuses any other society.
 * {@link #confirmProviderExecution} is not a user request: it has no request society, so the same
 * call binds the society of the verified provider confirmation explicitly.
 */
@Service
public class PayoutService {

    private static final Logger logger = LoggerFactory.getLogger(PayoutService.class);

    private final TenantSql tenantSql;
    private final VendorPayoutRepository payouts;
    private final PayoutLedgerRepository ledger;
    private final AccountingPeriodService accountingPeriods;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public PayoutService(
            TenantSql tenantSql,
            VendorPayoutRepository payouts,
            PayoutLedgerRepository ledger,
            AccountingPeriodService accountingPeriods,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.payouts = payouts;
        this.ledger = ledger;
        this.accountingPeriods = accountingPeriods;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public VendorPayout request(
            UUID tenantId,
            UUID makerId,
            String vendorReference,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor,
            String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        String reference = vendorReference.trim();
        var existing = payouts.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matchingRequest(
                    existing.get(),
                    tenantId,
                    makerId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }

        Instant now = Instant.now();
        VendorPayout payout;
        try {
            payout = VendorPayout.request(
                    UUID.randomUUID(),
                    tenantId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor,
                    makerId,
                    key,
                    now);
        } catch (IllegalArgumentException exception) {
            throw new PayoutRequestException(exception.getMessage());
        }
        if (!payouts.insert(payout)) {
            VendorPayout concurrent = payouts.findByIdempotencyKey(key)
                    .orElseThrow(() -> new PayoutConflictException("The payout request could not be created"));
            return matchingRequest(
                    concurrent,
                    tenantId,
                    makerId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }
        payouts.appendAction(payout, "REQUESTED", makerId, key, now);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_REQUESTED, event(payout)));
        return payout;
    }

    @Transactional
    public VendorPayout approve(UUID tenantId, UUID checkerId, UUID payoutId, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (current.status() != PayoutStatus.REQUESTED) {
            if (checkerId.equals(current.checkerId())) {
                return current;
            }
            throw new PayoutConflictException("The payout was already approved by another checker");
        }

        Instant now = Instant.now();
        VendorPayout approved = current.approve(checkerId, now);
        payouts.saveApproval(approved);
        payouts.appendAction(approved, "APPROVED", checkerId, key, now);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_APPROVED, event(approved)));
        return approved;
    }

    /**
     * Hands an approved payout to the payment aggregator (ADR-0003).
     *
     * <p>This records intent only. The payout becomes {@code SUBMITTED} and a
     * {@code treasury.payout.submitted} event is written for the payment-aggregator adapter that
     * initiates the transfer. No ledger journal is posted and the payout is not {@code EXECUTED}
     * until {@link #confirmProviderExecution} records verified provider success.
     */
    @Transactional
    public VendorPayout submitForExecution(UUID tenantId, UUID actorId, UUID payoutId, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (current.status() == PayoutStatus.SUBMITTED || current.status() == PayoutStatus.EXECUTED) {
            return current;
        }
        if (current.status() != PayoutStatus.APPROVED) {
            throw new PayoutConflictException("An unapproved payout cannot execute");
        }

        resolvePostingPeriod(current);
        ledger.requireAccountsAvailable();
        Instant now = Instant.now();
        VendorPayout submitted = current.submit(now);
        payouts.saveSubmission(submitted);
        payouts.appendAction(submitted, "SUBMITTED", actorId, key, now);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_SUBMITTED, event(submitted)));
        return submitted;
    }

    /**
     * Records that the payment aggregator moved the money for a submitted payout.
     *
     * <p>This is the only path to {@code EXECUTED}. It posts the payout journal and writes
     * {@code treasury.payout.executed} in one transaction. The caller must be a payment-aggregator
     * adapter that has verified the provider webhook signature; no such adapter exists yet and no
     * HTTP endpoint reaches this method. Redelivery of the same provider result is a no-op.
     */
    @Transactional
    public VendorPayout confirmProviderExecution(UUID tenantId, ProviderPayoutConfirmation confirmation) {
        tenantSql.setTenant(tenantId);
        VendorPayout current = payouts.findForUpdate(confirmation.payoutId())
                .orElseThrow(PayoutNotFoundException::new);
        if (confirmation.amountMinor() != current.netAmountMinor()) {
            throw new PayoutConflictException("The provider amount does not match the payout net amount");
        }
        if (current.status() == PayoutStatus.EXECUTED) {
            if (confirmation.providerReference().equals(current.providerReference())) {
                return current;
            }
            throw new PayoutConflictException("The payout was already confirmed with another provider reference");
        }
        if (current.status() != PayoutStatus.SUBMITTED) {
            throw new PayoutConflictException("Only a submitted payout can be confirmed as executed");
        }
        UUID transactionId;
        try {
            PostingPeriod period = resolvePostingPeriod(current);
            transactionId = ledger.post(
                    current, period, "payment-aggregator:" + confirmation.providerEventId());
        } catch (PayoutConflictException exception) {
            logger.warn(
                    "Provider-confirmed payout could not be booked for tenant {} payout {}: {}",
                    tenantId,
                    confirmation.payoutId(),
                    exception.getMessage());
            throw exception;
        }
        Instant now = Instant.now();
        VendorPayout executed = current.execute(transactionId, confirmation.providerReference(), now);
        payouts.saveExecution(executed);
        payouts.appendAction(executed, "EXECUTED", null, confirmation.providerEventId(), now);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_EXECUTED, event(executed)));
        return executed;
    }

    private PostingPeriod resolvePostingPeriod(VendorPayout payout) {
        try {
            return accountingPeriods.resolveForPosting(
                    payout.tenantId(), payout.payoutDate(), EntryKind.ORDINARY, PostingSource.USER);
        } catch (AccountingPeriodConflictException exception) {
            throw new PayoutConflictException("No open accounting period contains the payout date");
        }
    }

    private VendorPayout matchingRequest(
            VendorPayout existing,
            UUID tenantId,
            UUID makerId,
            String vendorReference,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor) {
        if (!existing.matchesRequest(
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                makerId)) {
            throw new PayoutConflictException("The idempotency key is already used for another payout request");
        }
        return existing;
    }

    private String idempotencyKey(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw new PayoutRequestException("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }

    private ObjectNode event(VendorPayout payout) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("payoutId", payout.id().toString())
                .put("status", payout.status().name())
                .put("vendorReference", payout.vendorReference())
                .put("payoutDate", payout.payoutDate().toString())
                .put("baseAmountMinor", payout.baseAmountMinor())
                .put("gstInputTaxMinor", payout.gstInputTaxMinor())
                .put("tdsWithheldMinor", payout.tdsWithheldMinor())
                .put("netAmountMinor", payout.netAmountMinor());
        if (payout.checkerId() != null) {
            payload.put("checkerId", payout.checkerId().toString());
        }
        if (payout.providerReference() != null) {
            payload.put("providerReference", payout.providerReference());
        }
        if (payout.ledgerTransactionId() != null) {
            payload.put("ledgerTransactionId", payout.ledgerTransactionId().toString());
        }
        return payload;
    }
}
