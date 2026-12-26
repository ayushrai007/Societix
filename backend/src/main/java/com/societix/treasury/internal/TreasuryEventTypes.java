package com.societix.treasury.internal;

import com.societix.platform.outbox.EventTypeDeclaration;
import com.societix.platform.outbox.EventTypeDeclarations;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Outbox event types written by treasury. The payout events other than {@code submitted} are records
 * only. {@code submitted} is the hand-off to the payment aggregator: {@link PayoutHandOffs} consumes it,
 * and its replay job hands off any submitted payout whose event was parked (SOC-111).
 */
@Component
class TreasuryEventTypes implements EventTypeDeclarations {

    static final String PAYOUT_REQUESTED = "treasury.payout.requested";
    static final String PAYOUT_APPROVED = "treasury.payout.approved";
    static final String PAYOUT_SUBMITTED = "treasury.payout.submitted";
    static final String PAYOUT_EXECUTED = "treasury.payout.executed";
    static final String PAYOUT_REJECTED = "treasury.payout.rejected";
    static final String PAYOUT_CANCELLED = "treasury.payout.cancelled";
    static final String PAYOUT_FAILED = "treasury.payout.failed";
    static final String PAYOUT_RETURNED = "treasury.payout.returned";
    static final String BILL_RECORDED = "treasury.vendor-bill.recorded";
    static final String BILL_APPROVED = "treasury.vendor-bill.approved";
    static final String BILL_CANCELLED = "treasury.vendor-bill.cancelled";
    static final String PURCHASE_REQUEST_SUBMITTED = "treasury.purchase-request.submitted";
    static final String PURCHASE_REQUEST_APPROVED = "treasury.purchase-request.approved";
    static final String PURCHASE_REQUEST_RETURNED = "treasury.purchase-request.returned";
    static final String PURCHASE_REQUEST_CANCELLED = "treasury.purchase-request.cancelled";
    static final String PURCHASE_ORDER_SUBMITTED = "treasury.purchase-order.submitted";
    static final String PURCHASE_ORDER_ISSUED = "treasury.purchase-order.issued";
    static final String PURCHASE_ORDER_RETURNED = "treasury.purchase-order.returned";
    static final String PURCHASE_ORDER_AMENDMENT_STARTED = "treasury.purchase-order.amendment-started";
    static final String PURCHASE_ORDER_CANCELLED = "treasury.purchase-order.cancelled";
    static final String PURCHASE_ORDER_CLOSED = "treasury.purchase-order.closed";
    static final String GOODS_RECEIPT_RECORDED = "treasury.goods-receipt.recorded";
    static final String GOODS_RECEIPT_HELD = "treasury.goods-receipt.held";
    static final String GOODS_RECEIPT_REJECTED = "treasury.goods-receipt.rejected";
    static final String GOODS_RECEIPT_REVERSED = "treasury.goods-receipt.reversed";
    /** Waits for the notification consumer, so no reminder is lost before one exists. */
    static final String CONTRACT_RENEWAL_DUE = "treasury.contract.renewal-due";
    /** Acknowledged by {@link AccountingPeriodEventHandlers}; the history row is the lasting record. */
    static final String PERIOD_HISTORY_CONSUMER = "treasury-period-history-v1";
    /** Acknowledged by {@link TreasuryRecordEventHandlers}; no feature consumes these yet. */
    static final String RECORD_HISTORY_CONSUMER = "treasury-record-history-v1";

    @Override
    public List<EventTypeDeclaration> eventTypes() {
        return List.of(
                EventTypeDeclaration.auditOnly(PAYOUT_REQUESTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_APPROVED, 1, "treasury"),
                EventTypeDeclaration.consumed(PAYOUT_SUBMITTED, 1, "treasury", PayoutHandOffs.HANDLER_KEY),
                EventTypeDeclaration.auditOnly(PAYOUT_EXECUTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_REJECTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_CANCELLED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_FAILED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PAYOUT_RETURNED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(BILL_RECORDED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(BILL_APPROVED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(BILL_CANCELLED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_REQUEST_SUBMITTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_REQUEST_APPROVED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_REQUEST_RETURNED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_REQUEST_CANCELLED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_SUBMITTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_ISSUED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_RETURNED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_AMENDMENT_STARTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_CANCELLED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(PURCHASE_ORDER_CLOSED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(GOODS_RECEIPT_RECORDED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(GOODS_RECEIPT_HELD, 1, "treasury"),
                EventTypeDeclaration.auditOnly(GOODS_RECEIPT_REJECTED, 1, "treasury"),
                EventTypeDeclaration.auditOnly(GOODS_RECEIPT_REVERSED, 1, "treasury"),
                EventTypeDeclaration.consumed("treasury.period.created", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.request-raised", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.request-decided", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.mode-changed", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.coverage-low", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.closing-started", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.closed", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.close-rejected", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.period.reopened", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.financial-year.closed", 1, "treasury", PERIOD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.contract.recorded", 1, "treasury", RECORD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed("treasury.contract.terminated", 1, "treasury", RECORD_HISTORY_CONSUMER),
                EventTypeDeclaration.awaitingConsumer(CONTRACT_RENEWAL_DUE, 1, "treasury"),
                EventTypeDeclaration.consumed("treasury.bank-account.recorded", 1, "treasury", RECORD_HISTORY_CONSUMER),
                EventTypeDeclaration.consumed(
                        "treasury.bank-signatories.changed", 1, "treasury", RECORD_HISTORY_CONSUMER));
    }
}
