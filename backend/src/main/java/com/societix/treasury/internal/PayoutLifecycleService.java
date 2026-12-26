package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.PayoutLedgerRepository;
import com.societix.treasury.data.PayoutProviderRepository;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutPeriodClosedException;
import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.domain.VendorPayout;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The end of a payout's life (SOC-111): reject and cancel before approval, the hand-off of a submitted
 * payout to the payment aggregator, and the aggregator's results. A result is stored once per
 * (provider, merchant reference, event id), so a redelivery changes nothing. A failure or return after
 * the journal was posted posts a reversal. A result that cannot be booked because no open period
 * accepts it opens a reconciliation case instead of failing.
 */
@Service
public class PayoutLifecycleService {

    /** What the aggregator reported. */
    public enum ProviderEventType {
        PAYOUT_SUCCESS,
        PAYOUT_FAILED,
        PAYOUT_RETURNED
    }

    /** One verified callback. {@code merchantRef} is the payout ID. */
    public record ProviderEvent(
            String provider, String eventId, ProviderEventType type, String merchantRef, String providerReference,
            Long amountMinor, String reason, byte[] digest) {}

    /** How a callback ended: {@code APPLIED}, {@code RECONCILIATION} or {@code REFUSED}, and whether it was a replay. */
    public record ProviderOutcome(String outcome, UUID payoutId, String detail, boolean replay) {}

    /** A payout with its closing details, history and open reconciliation cases. */
    public record PayoutView(
            VendorPayout payout,
            Optional<VendorPayoutRepository.Closure> closure,
            List<VendorPayoutRepository.HistoryRow> history,
            List<PayoutProviderRepository.ReconciliationCase> cases) {}

    private final TenantSql tenantSql;
    private final VendorPayoutRepository payouts;
    private final PayoutProviderRepository provider;
    private final PayoutLedgerRepository ledger;
    private final AccountingPeriodService periods;
    private final PayoutService payoutService;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final List<PayoutProviderGateway> gateways;
    private final TransactionTemplate newTransaction;
    private final Clock clock = Clock.systemUTC();
    private final PayoutApprovals approvals;

    public PayoutLifecycleService(
            TenantSql tenantSql,
            VendorPayoutRepository payouts,
            PayoutProviderRepository provider,
            PayoutLedgerRepository ledger,
            AccountingPeriodService periods,
            PayoutService payoutService,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            List<PayoutProviderGateway> gateways,
            PlatformTransactionManager transactionManager,
            PayoutApprovals approvals) {
        this.approvals = approvals;
        this.tenantSql = tenantSql;
        this.payouts = payouts;
        this.provider = provider;
        this.ledger = ledger;
        this.periods = periods;
        this.payoutService = payoutService;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.gateways = gateways;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ---- reads ---------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PayoutView get(UUID tenantId, UUID payoutId) {
        tenantSql.setTenant(tenantId);
        VendorPayout payout = payouts.findById(payoutId).orElseThrow(PayoutNotFoundException::new);
        return new PayoutView(payout, payouts.closure(payoutId), payouts.history(payoutId), provider.cases(payoutId));
    }

    /** Newest first; {@code limit} rows after the cursor. */
    @Transactional(readOnly = true)
    public List<VendorPayout> page(UUID tenantId, PayoutStatus status, Instant beforeRequestedAt, UUID beforeId, int limit) {
        tenantSql.setTenant(tenantId);
        return payouts.page(status, beforeRequestedAt, beforeId, limit);
    }

    // ---- reject and cancel ---------------------------------------------------------------------------

    /** A checker other than the maker declines a requested payout. */
    @Transactional
    public VendorPayout reject(UUID tenantId, UUID checkerId, UUID payoutId, long expectedVersion, String reason,
            String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        VendorPayout current = requested(payoutId, expectedVersion);
        if (current.makerId().equals(checkerId)) {
            throw new PayoutConflictException(PayoutConflictException.Kind.MAKER_CHECKER,
                    "The treasurer who requested the payout cannot reject it; cancel it instead");
        }
        String text = reason(reason);
        approvals.reject(current, checkerId, text);
        VendorPayout rejected = close(current, PayoutStatus.REJECTED, checkerId, text, null, idempotencyKey,
                checkerId);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_REJECTED, payload(rejected, null)));
        return rejected;
    }

    /**
     * The maker, a treasurer or an accountant, withdraws their own payout before it is approved. Only
     * the maker may; checkers reject instead.
     */
    @Transactional
    public VendorPayout cancel(UUID tenantId, UUID makerId, UUID payoutId, long expectedVersion, String reason,
            String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        VendorPayout current = requested(payoutId, expectedVersion);
        if (!current.makerId().equals(makerId)) {
            throw new PayoutConflictException(PayoutConflictException.Kind.MAKER_CHECKER,
                    "Only the user who requested the payout can cancel it");
        }
        String text = reason == null || reason.isBlank() ? "Cancelled by the user who requested it" : reason(reason);
        approvals.close(current);
        VendorPayout cancelled = close(current, PayoutStatus.CANCELLED, makerId, text, null, idempotencyKey, makerId);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_CANCELLED, payload(cancelled, null)));
        return cancelled;
    }

    private VendorPayout requested(UUID payoutId, long expectedVersion) {
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (current.status() != PayoutStatus.REQUESTED) {
            throw new PayoutConflictException("Only a payout awaiting approval can be rejected or cancelled");
        }
        if (current.version() != expectedVersion) {
            throw new PayoutConflictException(PayoutConflictException.Kind.STALE_VERSION,
                    "The payout has changed; its current version is " + current.version());
        }
        return current;
    }

    // ---- hand-off to the provider --------------------------------------------------------------------

    /**
     * Hands a submitted payout to the enabled provider once. A payout that is no longer submitted, or
     * already handed off, is left as it is. Without an enabled provider this fails, so the event retries
     * and the replay job sends it later.
     */
    @Transactional
    public boolean handOff(UUID tenantId, UUID payoutId) {
        tenantSql.setTenant(tenantId);
        VendorPayout payout = payouts.findForUpdate(payoutId).orElse(null);
        if (payout == null || payout.status() != PayoutStatus.SUBMITTED || provider.handedOff(payoutId)) {
            return false;
        }
        PayoutProviderGateway gateway = gateways.stream().filter(PayoutProviderGateway::enabled).findFirst()
                .orElseThrow(() -> new IllegalStateException("No payment aggregator is configured for payouts"));
        String providerPayoutId = gateway.handOff(payout);
        Instant now = now();
        if (provider.recordHandOff(tenantId, payoutId, gateway.name(), providerPayoutId, now)) {
            payouts.appendAction(payout, "HANDED_TO_PROVIDER", null, gateway.name() + ":" + providerPayoutId, now);
            return true;
        }
        return false;
    }

    /** Submitted payouts of the society with no hand-off yet. */
    @Transactional(readOnly = true)
    public List<UUID> unsentSubmissions(UUID tenantId, int limit) {
        tenantSql.setTenant(tenantId);
        return provider.unsentSubmissions(limit);
    }

    // ---- provider results ----------------------------------------------------------------------------

    /** The callback signature does not match the provider's secret ({@code 401}). */
    public static final class InvalidSignatureException extends RuntimeException {
        InvalidSignatureException() {
            super("The provider callback signature is not valid");
        }
    }

    /**
     * Verifies and applies a raw callback. {@code signature} is {@code sha256=} and the lower-case hex
     * HMAC-SHA256 of the body under the provider's secret. An unknown or disabled provider is not found.
     */
    public ProviderOutcome receive(String providerName, byte[] body, String signature) {
        PayoutProviderGateway gateway = gateways.stream()
                .filter(candidate -> candidate.enabled() && candidate.name().equals(providerName))
                .findFirst()
                .orElseThrow(PayoutNotFoundException::new);
        if (!validSignature(gateway.webhookSecret(), body, signature)) {
            throw new InvalidSignatureException();
        }
        tools.jackson.databind.JsonNode json;
        try {
            json = jsonMapper.readTree(body);
        } catch (RuntimeException exception) {
            throw new PayoutRequestException("The callback body is not valid JSON");
        }
        ProviderEventType type;
        try {
            type = ProviderEventType.valueOf(text(json, "type", true));
        } catch (IllegalArgumentException exception) {
            throw new PayoutRequestException("type must be PAYOUT_SUCCESS, PAYOUT_FAILED or PAYOUT_RETURNED");
        }
        tools.jackson.databind.JsonNode amount = json.get("amountMinor");
        // asLong() keeps only the low 64 bits of a larger integer, so a huge amount could pass as the right one.
        if (amount != null && !amount.isNull() && !(amount.canConvertToExactIntegral() && amount.canConvertToLong())) {
            throw new PayoutRequestException("amountMinor must be a whole number of paise within the signed 64-bit range");
        }
        return apply(new ProviderEvent(gateway.name(), text(json, "eventId", true), type, text(json, "merchantRef", true),
                text(json, "providerReference", false), amount == null || amount.isNull() ? null : amount.asLong(),
                text(json, "reason", false), sha256(body)));
    }

    private static String text(tools.jackson.databind.JsonNode json, String field, boolean required) {
        tools.jackson.databind.JsonNode value = json.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) {
            if (required) {
                throw new PayoutRequestException(field + " is required");
            }
            return null;
        }
        String text = value.asText().trim();
        if (text.length() > 200 && !field.equals("reason")) {
            throw new PayoutRequestException(field + " must be at most 200 characters");
        }
        return text;
    }

    static boolean validSignature(byte[] secret, byte[] body, String signature) {
        if (signature == null || !signature.startsWith("sha256=")) {
            return false;
        }
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"));
            byte[] expected = mac.doFinal(body);
            byte[] supplied = java.util.HexFormat.of().parseHex(signature.substring("sha256=".length()));
            return java.security.MessageDigest.isEqual(expected, supplied);
        } catch (IllegalArgumentException | java.security.GeneralSecurityException exception) {
            return false;
        }
    }

    private static byte[] sha256(byte[] body) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(body);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** Applies one verified callback; a replay of a stored one returns its first outcome. */
    public ProviderOutcome apply(ProviderEvent event) {
        UUID payoutId = payoutId(event.merchantRef());
        UUID tenantId = newTransaction.execute(status -> provider.societyOf(payoutId))
                .orElseThrow(PayoutNotFoundException::new);
        Optional<ProviderOutcome> replay = replay(tenantId, event);
        if (replay.isPresent()) {
            return replay.get();
        }
        try {
            return newTransaction.execute(status -> {
                tenantSql.setTenant(tenantId);
                applyInTransaction(tenantId, payoutId, event);
                provider.insertEvent(tenantId, event.provider(), event.merchantRef(), event.eventId(),
                        event.type().name(), event.digest(), payoutId, "APPLIED", null);
                return new ProviderOutcome("APPLIED", payoutId, null, false);
            });
        } catch (DuplicateKeyException concurrentDelivery) {
            return replay(tenantId, event).orElseThrow(() -> concurrentDelivery);
        } catch (PayoutPeriodClosedException closed) {
            return record(tenantId, payoutId, event, "RECONCILIATION", closed.getMessage());
        } catch (PayoutConflictException | PayoutRequestException | IllegalArgumentException refused) {
            return record(tenantId, payoutId, event, "REFUSED", refused.getMessage());
        }
    }

    private Optional<ProviderOutcome> replay(UUID tenantId, ProviderEvent event) {
        return newTransaction.execute(status -> {
            tenantSql.setTenant(tenantId);
            return provider.findEvent(event.provider(), event.merchantRef(), event.eventId()).map(stored -> {
                if (!java.security.MessageDigest.isEqual(stored.digest(), event.digest())) {
                    throw new PayoutConflictException(PayoutConflictException.Kind.IDEMPOTENCY_CONFLICT,
                            "This provider event was already received with another body");
                }
                return new ProviderOutcome(stored.outcome(), stored.payoutId(), stored.detail(), true);
            });
        });
    }

    private ProviderOutcome record(UUID tenantId, UUID payoutId, ProviderEvent event, String outcome, String detail) {
        try {
            return newTransaction.execute(status -> {
                tenantSql.setTenant(tenantId);
                long stored = provider.insertEvent(tenantId, event.provider(), event.merchantRef(), event.eventId(),
                        event.type().name(), event.digest(), payoutId, outcome, detail);
                if (outcome.equals("RECONCILIATION")) {
                    VendorPayout payout = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
                    String reference = event.providerReference() == null ? event.eventId() : event.providerReference();
                    long amount = event.amountMinor() == null ? payout.netAmountMinor() : event.amountMinor();
                    provider.openCase(tenantId, payoutId, stored, reference, amount,
                            event.type().name() + " could not be booked: " + detail);
                    payouts.appendAction(payout, "RECONCILIATION_OPENED", null, event.provider() + ":" + event.eventId(),
                            now());
                }
                return new ProviderOutcome(outcome, payoutId, detail, false);
            });
        } catch (DuplicateKeyException concurrentDelivery) {
            return replay(tenantId, event).orElseThrow(() -> concurrentDelivery);
        }
    }

    private void applyInTransaction(UUID tenantId, UUID payoutId, ProviderEvent event) {
        switch (event.type()) {
            case PAYOUT_SUCCESS -> {
                if (event.amountMinor() == null || event.providerReference() == null) {
                    throw new PayoutRequestException("A success needs providerReference and amountMinor");
                }
                payoutService.confirmProviderExecution(tenantId, new ProviderPayoutConfirmation(
                        payoutId, event.providerReference(), event.provider() + ":" + event.eventId(),
                        event.amountMinor()));
            }
            case PAYOUT_FAILED -> fail(payoutId, PayoutStatus.FAILED, event);
            case PAYOUT_RETURNED -> fail(payoutId, PayoutStatus.RETURNED, event);
        }
    }

    /** A failure before execution closes the payout; after execution, it and a return post a reversal. */
    private void fail(UUID payoutId, PayoutStatus closing, ProviderEvent event) {
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        boolean allowed = closing == PayoutStatus.FAILED
                ? current.status() == PayoutStatus.SUBMITTED || current.status() == PayoutStatus.EXECUTED
                : current.status() == PayoutStatus.EXECUTED;
        if (!allowed) {
            throw new PayoutConflictException("A " + closing.name().toLowerCase() + " result does not fit a "
                    + current.status().name().toLowerCase() + " payout");
        }
        String reason = event.reason() == null || event.reason().isBlank()
                ? "Reported by the payment aggregator" : reason(event.reason());
        UUID reversal = null;
        if (current.status() == PayoutStatus.EXECUTED) {
            PostingPeriod period;
            try {
                period = periods.resolveForPosting(current.tenantId(), AccountingCalendar.today(clock),
                        EntryKind.ORDINARY, PostingSource.AUTOMATED);
            } catch (AccountingPeriodConflictException exception) {
                throw new PayoutPeriodClosedException("No open accounting period accepts the reversal");
            }
            reversal = ledger.reverse(current, period, "payment-aggregator:" + event.provider() + ":" + event.eventId(),
                    reason);
        }
        VendorPayout closed = close(current, closing, null, reason, reversal, event.provider() + ":" + event.eventId(), null);
        if (closing == PayoutStatus.FAILED) {
            outbox.append(new OutboxEvent(current.tenantId(), TreasuryEventTypes.PAYOUT_FAILED, payload(closed, reversal)));
        } else {
            outbox.append(new OutboxEvent(current.tenantId(), TreasuryEventTypes.PAYOUT_RETURNED, payload(closed, reversal)));
        }
    }

    private VendorPayout close(VendorPayout current, PayoutStatus closing, UUID closedBy, String reason,
            UUID reversal, String key, UUID actor) {
        Instant now = now();
        VendorPayout closed = current.close(closing);
        if (!payouts.saveClosure(closed, current.status(), closedBy, now, reason, reversal)) {
            throw new PayoutConflictException("The payout changed while it was being closed");
        }
        payouts.appendAction(closed, closing.name(), actor, key, now);
        return payouts.findById(current.id()).orElseThrow();
    }

    private tools.jackson.databind.node.ObjectNode payload(VendorPayout payout, UUID reversal) {
        return jsonMapper.createObjectNode()
                .put("payoutId", payout.id().toString())
                .put("status", payout.status().name())
                .put("vendorId", payout.vendorId().toString())
                .put("netAmountMinor", payout.netAmountMinor())
                .put("reversalTransactionId", reversal == null ? null : reversal.toString());
    }

    private static UUID payoutId(String merchantRef) {
        try {
            return UUID.fromString(merchantRef);
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new PayoutNotFoundException();
        }
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new PayoutRequestException("A reason is required");
        }
        String trimmed = reason.trim();
        if (trimmed.length() > 500) {
            throw new PayoutRequestException("The reason must be at most 500 characters");
        }
        return trimmed;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
