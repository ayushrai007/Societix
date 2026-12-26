package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalConflictException;
import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.GoodsReceiptRepository;
import com.societix.treasury.data.PurchaseOrderRepository;
import com.societix.treasury.domain.GoodsReceipt;
import com.societix.treasury.domain.GoodsReceiptStatus;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseOrder;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Goods receipts against purchase orders (SOC-115 part 2). A receipt within what remains on every
 * order line it names is recorded at once. A receipt that takes a line past what remains waits for its
 * own approval round ({@link #SUBJECT_TYPE}, for the value of the excess); while it waits, the order
 * takes no other receipt, amendment, close or cancellation. Every command locks the order first.
 */
@Service
public class GoodsReceiptService {

    public static final String SUBJECT_TYPE = "GOODS_RECEIPT";

    private final TenantSql tenantSql;
    private final PurchaseOrderRepository orders;
    private final GoodsReceiptRepository receipts;
    private final PurchaseOrderService orderService;
    private final ApprovalEngine approvals;
    private final BusinessCalendar calendar;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public GoodsReceiptService(
            TenantSql tenantSql,
            PurchaseOrderRepository orders,
            GoodsReceiptRepository receipts,
            PurchaseOrderService orderService,
            ApprovalEngine approvals,
            BusinessCalendar calendar,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.orders = orders;
        this.receipts = receipts;
        this.orderService = orderService;
        this.approvals = approvals;
        this.calendar = calendar;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** A received line: the order line by its id, or by its current position, and the quantity. */
    public record LineDetails(UUID orderLineId, Integer orderLineNo, BigDecimal qty) {}

    public record ReceiptDetails(java.time.LocalDate receivedOn, String note, List<LineDetails> lines) {}

    /**
     * Records goods received against an issued order, at the order version the maker saw. Refused while
     * another receipt of the order waits for approval. {@code receivedOn} empty is today; it is never in
     * the future.
     */
    @Transactional
    public GoodsReceipt record(UUID tenantId, UUID userId, UUID orderId, long expectedOrderVersion,
            ReceiptDetails details) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        if (!order.status().issued()) {
            throw ProcurementException.receiptTransition("The purchase order is "
                    + order.status().name().toLowerCase() + "; goods are received only against an issued order");
        }
        PurchaseOrderService.requireVersion(order, expectedOrderVersion);
        if (receipts.pendingForOrder(orderId)) {
            throw ProcurementException.receiptTransition(
                    "Another goods receipt of the order waits for over-receipt approval");
        }
        java.time.LocalDate today = calendar.today(tenantId);
        java.time.LocalDate receivedOn = details.receivedOn() != null ? details.receivedOn() : today;
        if (receivedOn.isAfter(today)) {
            throw ProcurementException.invalidReceipt("receivedOn cannot be in the future");
        }
        if (details.lines() == null || details.lines().isEmpty()
                || details.lines().size() > PurchaseRequestService.MAX_LINES) {
            throw ProcurementException.invalidReceipt(
                    "A goods receipt needs between 1 and " + PurchaseRequestService.MAX_LINES + " lines");
        }
        List<GoodsReceipt.Line> lines = new ArrayList<>();
        long excess = 0;
        for (int index = 0; index < details.lines().size(); index++) {
            LineDetails line = Objects.requireNonNull(details.lines().get(index));
            PurchaseOrder.Line ordered = orderLine(order, line);
            if (lines.stream().anyMatch(other -> other.orderLineId().equals(ordered.id()))) {
                throw ProcurementException.invalidReceipt("Order line " + ordered.lineNo() + " appears more than once");
            }
            BigDecimal qty;
            try {
                qty = PurchaseRequestService.quantity(line.qty());
            } catch (ProcurementException exception) {
                throw ProcurementException.invalidReceipt(exception.getMessage());
            }
            BigDecimal remaining = ordered.remainingQty();
            BigDecimal excessQty = qty.subtract(remaining.max(BigDecimal.ZERO)).max(BigDecimal.ZERO)
                    .setScale(3);
            excess = Math.addExact(excess, OrderTerms.excessValue(ordered, excessQty));
            lines.add(new GoodsReceipt.Line(index + 1, ordered.id(), qty, remaining.setScale(3), excessQty));
        }
        boolean over = lines.stream().anyMatch(line -> line.excessQty().signum() > 0);
        UUID id = UUID.randomUUID();
        GoodsReceipt receipt = new GoodsReceipt(id, tenantId, receipts.nextNumber(tenantId), orderId, receivedOn,
                PurchaseRequestService.blankToNull(details.note()),
                over ? GoodsReceiptStatus.PENDING_APPROVAL : GoodsReceiptStatus.RECORDED, excess, null, null, null,
                null, null, null, null, userId, null, null, null, null, 0, lines);
        ApprovalRound round = null;
        if (over) {
            String digest = OrderTerms.receiptDigest(jsonMapper, receipt, order.revision());
            round = approvals.open(tenantId, SUBJECT_TYPE, id, digest, excess, userId);
            receipt = new GoodsReceipt(id, tenantId, receipt.number(), orderId, receivedOn, receipt.note(),
                    receipt.status(), excess, round.id(), round.policyId(), round.policyVersion(), digest, null, null,
                    null, userId, null, null, null, null, 0, lines);
        }
        receipts.insert(receipt);
        if (!over) {
            orderService.refreshReceivedStatus(orderId);
        }
        GoodsReceipt recorded = receipts.find(id).orElseThrow();
        if (over) {
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.GOODS_RECEIPT_HELD,
                    event(recorded, round.id())));
        } else {
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.GOODS_RECEIPT_RECORDED, event(recorded, null)));
        }
        return recorded;
    }

    @Transactional(readOnly = true)
    public List<GoodsReceipt> list(UUID tenantId, UUID orderId) {
        tenantSql.setTenant(tenantId);
        orders.find(orderId).orElseThrow(ProcurementException::orderNotFound);
        return receipts.forOrder(orderId);
    }

    @Transactional(readOnly = true)
    public GoodsReceipt get(UUID tenantId, UUID orderId, UUID receiptId) {
        tenantSql.setTenant(tenantId);
        return receipts.find(receiptId).filter(receipt -> receipt.orderId().equals(orderId))
                .orElseThrow(ProcurementException::receiptNotFound);
    }

    /** Reverses a recorded receipt of an issued order: its quantities stop counting. */
    @Transactional
    public GoodsReceipt reverse(UUID tenantId, UUID actorId, UUID orderId, UUID receiptId, long expectedVersion,
            String reason) {
        tenantSql.setTenant(tenantId);
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw ProcurementException.invalidReceipt("reason must contain between 1 and 500 characters");
        }
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        GoodsReceipt receipt = receipts.findForUpdate(receiptId).filter(found -> found.orderId().equals(orderId))
                .orElseThrow(ProcurementException::receiptNotFound);
        if (receipt.status() != GoodsReceiptStatus.RECORDED) {
            throw ProcurementException.receiptTransition(
                    "The goods receipt is " + receipt.status().name().toLowerCase() + "; only a recorded one is reversed");
        }
        if (!order.status().issued()) {
            throw ProcurementException.receiptTransition("The purchase order is "
                    + order.status().name().toLowerCase() + "; receipts are reversed only while it is issued");
        }
        if (receipt.version() != expectedVersion) {
            throw ProcurementException.staleVersion("goods receipt", receipt.version());
        }
        receipts.reverse(receiptId, actorId, PurchaseRequestService.now(), reason.strip());
        orderService.refreshReceivedStatus(orderId);
        GoodsReceipt reversed = receipts.find(receiptId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.GOODS_RECEIPT_REVERSED, event(reversed, null)));
        return reversed;
    }

    /**
     * A decision on an over-receipt's round from the approvals inbox. The person who recorded the receipt
     * cannot decide; an approval records the receipt with its excess, a rejection leaves nothing received.
     */
    @Transactional
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision,
            String reason) {
        tenantSql.setTenant(tenantId);
        GoodsReceipt seen = receipts.find(round.subjectId()).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Goods receipt not found"));
        PurchaseOrder order = orders.findForUpdate(seen.orderId()).orElseThrow();
        GoodsReceipt receipt = receipts.findForUpdate(seen.id()).orElseThrow();
        if (receipt.status() != GoodsReceiptStatus.PENDING_APPROVAL || !round.id().equals(receipt.approvalRoundId())) {
            throw new ApprovalConflictException("The goods receipt is not waiting for this approval round");
        }
        if (deciderId.equals(receipt.recordedBy())) {
            throw new ApprovalConflictException("The person who recorded the goods receipt cannot decide on it");
        }
        String live = OrderTerms.receiptDigest(jsonMapper, receipt, order.revision());
        if (!live.equals(round.subjectDigest()) || !live.equals(receipt.termsDigest())) {
            throw new ApprovalConflictException("The goods receipt no longer matches the approval round");
        }
        ApprovalRound after = approvals.record(tenantId, round.id(), deciderId, decision, reason);
        if (after.status() == ApprovalRoundStatus.APPROVED) {
            receipts.approve(receipt.id(), deciderId, PurchaseRequestService.now());
            orderService.refreshReceivedStatus(order.id());
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.GOODS_RECEIPT_RECORDED,
                    event(receipts.find(receipt.id()).orElseThrow(), round.id())));
        } else if (after.status() == ApprovalRoundStatus.REJECTED) {
            receipts.reject(receipt.id(), deciderId, PurchaseRequestService.now(), reason.strip());
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.GOODS_RECEIPT_REJECTED,
                    event(receipts.find(receipt.id()).orElseThrow(), round.id())));
        }
    }

    private static PurchaseOrder.Line orderLine(PurchaseOrder order, LineDetails line) {
        if (line.orderLineId() == null && line.orderLineNo() == null) {
            throw ProcurementException.invalidReceipt("Each line names its order line by orderLineId or orderLineNo");
        }
        PurchaseOrder.Line found = order.lines().stream()
                .filter(candidate -> line.orderLineId() != null ? candidate.id().equals(line.orderLineId())
                        : candidate.lineNo() == line.orderLineNo())
                .findFirst()
                .orElseThrow(() -> ProcurementException.invalidReceipt((line.orderLineId() != null
                        ? "orderLineId " + line.orderLineId() : "orderLineNo " + line.orderLineNo())
                        + " is not a current line of the purchase order"));
        if (line.orderLineNo() != null && found.lineNo() != line.orderLineNo()) {
            throw ProcurementException.invalidReceipt("orderLineId and orderLineNo name different order lines");
        }
        return found;
    }

    private ObjectNode event(GoodsReceipt receipt, UUID roundId) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("receiptId", receipt.id().toString())
                .put("number", receipt.number())
                .put("orderId", receipt.orderId().toString())
                .put("status", receipt.status().name())
                .put("excessMinor", receipt.excessMinor());
        if (roundId != null) {
            payload.put("approvalRoundId", roundId.toString());
        }
        return payload;
    }
}
