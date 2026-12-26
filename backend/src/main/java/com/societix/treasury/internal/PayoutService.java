package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.PayoutLedgerRepository;
import com.societix.treasury.data.VendorBankRevisionRepository;
import com.societix.treasury.data.VendorBillRepository;
import com.societix.treasury.data.VendorBillRepository.Allocation;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.domain.ProviderPayoutConfirmation;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorBankRevision;
import com.societix.treasury.domain.VendorPayout;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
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
 *
 * <p>SOC-112: a payout names a vendor from the vendor master. Approval snapshots the vendor's current
 * approved bank account, and submission refuses a snapshot that is no longer current.
 */
@Service
public class PayoutService {

    private static final Logger logger = LoggerFactory.getLogger(PayoutService.class);

    private final TenantSql tenantSql;
    private final VendorPayoutRepository payouts;
    private final VendorRepository vendors;
    private final VendorBankRevisionRepository bankRevisions;
    private final PayoutLedgerRepository ledger;
    private final AccountingPeriodService accountingPeriods;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final PayoutApprovals approvals;
    private final VendorBillRepository billRepository;

    public PayoutService(
            TenantSql tenantSql,
            VendorPayoutRepository payouts,
            VendorRepository vendors,
            VendorBankRevisionRepository bankRevisions,
            PayoutLedgerRepository ledger,
            AccountingPeriodService accountingPeriods,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PayoutApprovals approvals, VendorBillRepository bills) {
        this.approvals = approvals;
        this.billRepository = bills;
        this.tenantSql = tenantSql;
        this.payouts = payouts;
        this.vendors = vendors;
        this.bankRevisions = bankRevisions;
        this.ledger = ledger;
        this.accountingPeriods = accountingPeriods;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public VendorPayout request(
            UUID tenantId,
            UUID makerId,
            UUID vendorId,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor,
            String idempotencyKey) {
        return request(tenantId, makerId, vendorId, payoutDate, baseAmountMinor, gstInputTaxMinor, tdsWithheldMinor,
                idempotencyKey, List.of());
    }

    /**
     * SOC-113: a payout with {@code bills} pays those approved bills. Its base amount is the total
     * allocated and it carries no GST or TDS, because each bill already booked them; its journal debits
     * the vendor's payable instead of expense.
     */
    @Transactional
    public VendorPayout request(
            UUID tenantId,
            UUID makerId,
            UUID vendorId,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor,
            String idempotencyKey,
            List<Allocation> bills) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        List<Allocation> allocations = allocations(bills, baseAmountMinor, gstInputTaxMinor, tdsWithheldMinor);
        var existing = payouts.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            requireSameBills(existing.get(), allocations);
            return matchingRequest(
                    existing.get(),
                    tenantId,
                    makerId,
                    vendorId,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }

        Vendor vendor = vendors.find(vendorId)
                .orElseThrow(() -> new PayoutRequestException("The vendor does not exist"));
        if (!vendor.active()) {
            throw new PayoutConflictException("The vendor is inactive");
        }

        Instant now = Instant.now();
        VendorPayout payout;
        try {
            payout = VendorPayout.request(
                    UUID.randomUUID(),
                    tenantId,
                    vendor.id(),
                    vendor.displayName(),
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
            requireSameBills(concurrent, allocations);
            return matchingRequest(
                    concurrent,
                    tenantId,
                    makerId,
                    vendorId,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }
        for (Allocation allocation : allocations) {
            try {
                billRepository.insertAllocation(tenantId, payout.id(), allocation);
            } catch (DataIntegrityViolationException exception) {
                throw new PayoutConflictException(
                        "Each bill must be an approved, unpaid bill of this vendor, and no bill can be paid more "
                                + "than it still owes");
            }
        }
        payouts.appendAction(payout, "REQUESTED", makerId, key, now);
        // SOC-114: the payout waits in the approvals inbox under the society's current payout policy.
        approvals.open(payout);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_REQUESTED, event(payout)));
        return payout;
    }

    @Transactional
    public VendorPayout approve(
            UUID tenantId, UUID checkerId, UUID payoutId, long expectedVersion, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = lockVendorThenPayout(payoutId);
        requireVersion(current, expectedVersion);
        if (current.status() != PayoutStatus.REQUESTED) {
            if (!checkerId.equals(current.checkerId())) {
                throw new PayoutConflictException("The payout was already approved by another checker");
            }
            if (payouts.acceptedForCurrentApproval(payoutId, key)) {
                return current;
            }
            if (payouts.acceptedForAnyApproval(payoutId, key)) {
                throw revokedKey();
            }
            // The same checker repeats the decision under a new key. Record the key against this
            // approval, so a bank-account change that revokes it also retires this key.
            payouts.appendAction(current, "APPROVAL_REPEATED", checkerId, key, Instant.now());
            return current;
        }

        // SOC-114: a key that already recorded this checker's decision on the payout's round replays it,
        // as long as the round still counts; under a multi-level policy that decision may have left the
        // payout requested, with no APPROVED action to find the key by.
        switch (approvals.keyed(current, checkerId, key)) {
            case STANDS -> {
                return current;
            }
            case REVOKED -> throw revokedKey();
            case NONE -> { }
        }
        if (payouts.acceptedForAnyApproval(payoutId, key)) {
            throw revokedKey();
        }
        VendorBankRevision bankAccount = bankRevisions.findCurrent(current.vendorId())
                .orElseThrow(() -> new PayoutConflictException("The vendor has no approved bank account"));

        Instant now = Instant.now();
        VendorPayout approved = current.approve(checkerId, bankAccount.id(), now);
        // SOC-114: the decision is recorded, with its key, on the payout's round for this bank account; a
        // round opened for an earlier account is superseded first. Under the default policy one approval
        // completes the round; a policy with more levels or approvals keeps the payout requested until
        // the round's last level is approved.
        if (approvals.approve(current, checkerId, key).status() != ApprovalRoundStatus.APPROVED) {
            return current;
        }
        payouts.saveApproval(approved);
        payouts.appendAction(approved, "APPROVED", checkerId, key, now);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PAYOUT_APPROVED, event(approved)));
        return approved;
    }

    /**
     * Throws {@link #revokedKey()} when this key was accepted for an approval of the payout that no
     * longer stands: the payout went back to {@code REQUESTED}, or a later approval replaced it. Used
     * before an idempotent replay, so a retried key never returns a revoked approval.
     */
    @Transactional
    public void refuseRevokedApprovalKey(UUID tenantId, UUID checkerId, UUID payoutId, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        // A decision this key recorded on a round that a bank-account change superseded no longer counts.
        if (approvals.keyed(current, checkerId, key) == PayoutApprovals.KeyedDecision.REVOKED) {
            throw revokedKey();
        }
        if (!payouts.acceptedForAnyApproval(payoutId, key)) {
            return;
        }
        if (current.status() == PayoutStatus.REQUESTED || !payouts.acceptedForCurrentApproval(payoutId, key)) {
            throw revokedKey();
        }
    }

    private static PayoutConflictException revokedKey() {
        return new PayoutConflictException(
                PayoutConflictException.Kind.IDEMPOTENCY_CONFLICT,
                "This Idempotency-Key was used for an approval that a bank account change revoked; "
                        + "approve again with a new key");
    }

    /**
     * Locks the payout's vendor, then the payout, in the same order as bank-account approval
     * ({@code VendorService.approveBankRevision} locks the vendor and then revokes approved payouts). A
     * bank-account change therefore either finishes first, so this sees the new account, or waits until
     * this decision has committed and then revokes it.
     */
    private VendorPayout lockVendorThenPayout(UUID payoutId) {
        UUID vendorId = payouts.vendorIdOf(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (!vendors.lockForPayoutDecision(vendorId)) {
            throw new PayoutNotFoundException();
        }
        return payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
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
    public VendorPayout submitForExecution(
            UUID tenantId, UUID actorId, UUID payoutId, long expectedVersion, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = lockVendorThenPayout(payoutId);
        requireVersion(current, expectedVersion);
        if (current.status() == PayoutStatus.SUBMITTED || current.status() == PayoutStatus.EXECUTED) {
            return current;
        }
        if (current.status() != PayoutStatus.APPROVED) {
            throw new PayoutConflictException("An unapproved payout cannot execute");
        }

        boolean snapshotCurrent = current.vendorBankRevisionId() != null
                && bankRevisions.findCurrent(current.vendorId())
                        .map(revision -> revision.id().equals(current.vendorBankRevisionId()))
                        .orElse(false);
        if (!snapshotCurrent) {
            throw new PayoutConflictException(
                    "The vendor's bank account changed after approval; the payout must be re-approved");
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
            throw new com.societix.treasury.domain.PayoutPeriodClosedException("No open accounting period contains the payout date");
        }
    }

    private VendorPayout matchingRequest(
            VendorPayout existing,
            UUID tenantId,
            UUID makerId,
            UUID vendorId,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor) {
        if (!existing.matchesRequest(
                tenantId,
                vendorId,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                makerId)) {
            throw new PayoutConflictException(
                    PayoutConflictException.Kind.IDEMPOTENCY_CONFLICT,
                    "The idempotency key is already used for another payout request");
        }
        return existing;
    }

    private static List<Allocation> allocations(
            List<Allocation> bills, long baseAmountMinor, long gstInputTaxMinor, long tdsWithheldMinor) {
        if (bills == null || bills.isEmpty()) {
            return List.of();
        }
        if (gstInputTaxMinor != 0 || tdsWithheldMinor != 0) {
            throw new PayoutRequestException(
                    "A payout against bills carries no GST or TDS; each bill already booked them");
        }
        long total = 0;
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        for (Allocation allocation : bills) {
            if (allocation == null || allocation.billId() == null || allocation.amountMinor() <= 0) {
                throw new PayoutRequestException("Each bill needs a billId and a positive amountMinor");
            }
            if (!seen.add(allocation.billId())) {
                throw new PayoutRequestException("A bill can appear only once in a payout");
            }
            try {
                total = Math.addExact(total, allocation.amountMinor());
            } catch (ArithmeticException exception) {
                throw new PayoutRequestException("The bill amounts are too large");
            }
        }
        if (total != baseAmountMinor) {
            throw new PayoutRequestException("baseAmountMinor must equal the total paid against the bills");
        }
        // The allocation trigger locks each bill as its row is inserted. Taking those locks in bill-id
        // order, whatever order the client sent, keeps two payouts over the same bills from deadlocking.
        return bills.stream().sorted(java.util.Comparator.comparing(Allocation::billId)).toList();
    }

    private void requireSameBills(VendorPayout existing, List<Allocation> allocations) {
        if (!new java.util.HashSet<>(billRepository.allocations(existing.id())).equals(new java.util.HashSet<>(allocations))) {
            throw new PayoutConflictException(
                    PayoutConflictException.Kind.IDEMPOTENCY_CONFLICT,
                    "The idempotency key is already used for another payout request");
        }
    }

    private static void requireVersion(VendorPayout current, long expectedVersion) {
        if (current.version() != expectedVersion) {
            throw new PayoutConflictException(
                    PayoutConflictException.Kind.STALE_VERSION,
                    "The payout has changed; its current version is " + current.version());
        }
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
                .put("vendorId", payout.vendorId().toString())
                .put("vendorReference", payout.vendorReference())
                .put("payoutDate", payout.payoutDate().toString())
                .put("baseAmountMinor", payout.baseAmountMinor())
                .put("gstInputTaxMinor", payout.gstInputTaxMinor())
                .put("tdsWithheldMinor", payout.tdsWithheldMinor())
                .put("netAmountMinor", payout.netAmountMinor());
        if (payout.checkerId() != null) {
            payload.put("checkerId", payout.checkerId().toString());
        }
        if (payout.vendorBankRevisionId() != null) {
            payload.put("vendorBankRevisionId", payout.vendorBankRevisionId().toString());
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
