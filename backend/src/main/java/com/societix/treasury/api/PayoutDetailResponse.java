package com.societix.treasury.api;

import com.societix.treasury.internal.PayoutLifecycleService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A payout with its closing details, action history and reconciliation cases (SOC-111). */
public record PayoutDetailResponse(
        PayoutResponse payout,
        Closure closure,
        List<HistoryEntry> history,
        List<ReconciliationCase> reconciliationCases,
        List<BillPayment> bills) {

    /** SOC-113: the vendor bills this payout pays, and how much of each. */
    public record BillPayment(UUID billId, long amountMinor) {}

    /** Who closed it (null when the payment aggregator did), when, why, and the reversal journal. */
    public record Closure(UUID closedBy, Instant closedAt, String reason, UUID reversalTransactionId) {}

    /** {@code actorId} is null for the payment aggregator's own steps. */
    public record HistoryEntry(String action, UUID actorId, Instant actedAt) {}

    public record ReconciliationCase(
            UUID id, String providerReference, long amountMinor, String reason, String status, Instant openedAt) {}

    static PayoutDetailResponse from(
            PayoutLifecycleService.PayoutView view,
            List<com.societix.treasury.data.VendorBillRepository.Allocation> allocations) {
        return new PayoutDetailResponse(
                PayoutResponse.from(view.payout()),
                view.closure().map(closure -> new Closure(
                        closure.closedBy(), closure.closedAt(), closure.reason(), closure.reversalTransactionId()))
                        .orElse(null),
                view.history().stream().map(row -> new HistoryEntry(row.action(), row.actorId(), row.actedAt())).toList(),
                view.cases().stream().map(found -> new ReconciliationCase(found.id(), found.providerReference(),
                        found.amountMinor(), found.reason(), found.status(), found.openedAt())).toList(),
                allocations.stream().map(row -> new BillPayment(row.billId(), row.amountMinor())).toList());
    }
}
