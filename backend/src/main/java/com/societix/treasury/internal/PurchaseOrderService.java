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
import com.societix.treasury.data.PurchaseRequestRepository;
import com.societix.treasury.data.QuotationRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseOrder;
import com.societix.treasury.domain.PurchaseOrderRevision;
import com.societix.treasury.domain.PurchaseOrderStatus;
import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.PurchaseRequestRevision;
import com.societix.treasury.domain.PurchaseRequestStatus;
import com.societix.treasury.domain.Quotation;
import com.societix.treasury.domain.Vendor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Purchase orders (SOC-115 part 2). An order is made from an approved purchase request's selected
 * quotation, whose lines it copies, or standalone, and edited as a draft. Submission freezes its terms
 * in a revision and opens an approval round ({@link #SUBJECT_TYPE}) that pins the policy version; the
 * last approval issues it. An amendment returns an issued order to draft as the next revision, to be
 * approved again; goods cannot be received while it is a draft, and vendor bills stay checked against
 * the issued revision ({@link PurchaseOrderRepository#issuedTerms}). Every command locks the order first.
 */
@Service
public class PurchaseOrderService {

    public static final String SUBJECT_TYPE = "PURCHASE_ORDER";

    private final TenantSql tenantSql;
    private final PurchaseOrderRepository orders;
    private final GoodsReceiptRepository receipts;
    private final PurchaseRequestRepository requests;
    private final QuotationRepository quotations;
    private final VendorRepository vendors;
    private final ApprovalEngine approvals;
    private final BusinessCalendar calendar;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public PurchaseOrderService(
            TenantSql tenantSql,
            PurchaseOrderRepository orders,
            GoodsReceiptRepository receipts,
            PurchaseRequestRepository requests,
            QuotationRepository quotations,
            VendorRepository vendors,
            ApprovalEngine approvals,
            BusinessCalendar calendar,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.orders = orders;
        this.receipts = receipts;
        this.requests = requests;
        this.quotations = quotations;
        this.vendors = vendors;
        this.approvals = approvals;
        this.calendar = calendar;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** An order line as the maker sends it; {@code id} names a current line to keep, empty for a new one. */
    public record LineDetails(
            UUID id,
            String description,
            String hsnSac,
            BigDecimal qty,
            String uom,
            long rateMinor,
            long discountMinor,
            long cgstMinor,
            long sgstMinor,
            long igstMinor) {}

    /** The order's terms; {@code lines} empty keeps the current lines. {@code orderDate} empty is today. */
    public record OrderDetails(
            LocalDate orderDate,
            LocalDate expectedDelivery,
            String deliveryTerms,
            String paymentTerms,
            List<LineDetails> lines) {}

    public record OrderView(PurchaseOrder order, List<PurchaseOrderRevision> revisions) {}

    /**
     * An order from an approved purchase request: the vendor and lines of the selected quotation in the
     * approved revision. The quotation's delivery and payment terms apply unless the maker gives others.
     * A request has at most one order that is not cancelled.
     */
    @Transactional
    public PurchaseOrder fromRequest(UUID tenantId, UUID makerId, UUID requestId, OrderDetails details) {
        tenantSql.setTenant(tenantId);
        if (details.lines() != null) {
            throw ProcurementException.invalidOrder(
                    "An order from a purchase request takes the selected quotation's lines; leave lines empty");
        }
        PurchaseRequest request = requests.findForUpdate(requestId).orElseThrow(ProcurementException::notFound);
        if (request.status() != PurchaseRequestStatus.APPROVED) {
            throw ProcurementException.orderTransition("The purchase request is "
                    + request.status().name().toLowerCase() + "; only an approved request is ordered");
        }
        if (orders.liveForRequest(requestId)) {
            throw ProcurementException.orderTransition(
                    "The purchase request already has a purchase order that is not cancelled");
        }
        PurchaseRequestRevision approved = requests.revision(requestId, request.revision())
                .filter(revision -> revision.outcome() == PurchaseRequestRevision.Outcome.APPROVED)
                .orElseThrow(() -> ProcurementException.orderTransition("The purchase request has no approved revision"));
        Quotation quotation = quotations.find(requestId, approved.selectedQuotationId()).orElseThrow();
        Vendor vendor = activeVendor(quotation.vendorId());
        List<PurchaseOrder.Line> lines = new ArrayList<>();
        for (Quotation.Line line : quotation.lines()) {
            lines.add(new PurchaseOrder.Line(UUID.randomUUID(), lines.size() + 1, line.requestLineId(),
                    line.description(), line.hsnSac(), line.qty(), line.uom(), line.rateMinor(), line.discountMinor(),
                    line.taxableMinor(), line.cgstMinor(), line.sgstMinor(), line.igstMinor(), line.lineTotalMinor(),
                    BigDecimal.ZERO.setScale(3)));
        }
        OrderDetails terms = new OrderDetails(details.orderDate(), details.expectedDelivery(),
                details.deliveryTerms() != null ? details.deliveryTerms() : quotation.deliveryTerms(),
                details.paymentTerms() != null ? details.paymentTerms() : quotation.paymentTerms(), null);
        return insert(tenantId, makerId, vendor, request.id(), approved.id(), quotation.id(), terms, lines);
    }

    /** A standalone order from an active vendor, with the maker's lines. */
    @Transactional
    public PurchaseOrder standalone(UUID tenantId, UUID makerId, UUID vendorId, OrderDetails details) {
        tenantSql.setTenant(tenantId);
        if (details.lines() == null) {
            throw ProcurementException.invalidOrder("A standalone purchase order needs between 1 and "
                    + PurchaseRequestService.MAX_LINES + " lines");
        }
        Vendor vendor = activeVendor(vendorId);
        return insert(tenantId, makerId, vendor, null, null, null, details, lines(details.lines(), List.of()));
    }

    private PurchaseOrder insert(UUID tenantId, UUID makerId, Vendor vendor, UUID requestId, UUID revisionId,
            UUID quotationId, OrderDetails details, List<PurchaseOrder.Line> lines) {
        LocalDate orderDate = details.orderDate() != null ? details.orderDate() : calendar.today(tenantId);
        checkDates(orderDate, details.expectedDelivery());
        PurchaseOrder order = new PurchaseOrder(UUID.randomUUID(), tenantId, orders.nextNumber(tenantId), vendor.id(),
                null, requestId, revisionId, quotationId, orderDate, details.expectedDelivery(),
                PurchaseRequestService.blankToNull(details.deliveryTerms()),
                PurchaseRequestService.blankToNull(details.paymentTerms()), amount(lines), gst(lines),
                amount(lines) + gst(lines), PurchaseOrderStatus.DRAFT, 1, null, makerId, PurchaseRequestService.now(),
                null, null, null, null, null, null, 0, lines);
        orders.insert(order);
        return orders.find(order.id()).orElseThrow();
    }

    /**
     * Replaces a draft's terms and, when given, its lines. An order from a request keeps the quotation's
     * lines until it is first issued; an amendment may change them, but a line never goes below the
     * quantity already received, and a line with receipts is never removed.
     */
    @Transactional
    public PurchaseOrder update(UUID tenantId, UUID orderId, long expectedVersion, OrderDetails details) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder current = draftForUpdate(orderId, expectedVersion);
        List<PurchaseOrder.Line> lines = current.lines();
        List<UUID> removed = List.of();
        if (details.lines() != null) {
            if (current.requestId() != null && current.issuedRevision() == null) {
                throw ProcurementException.orderTransition("An order from a purchase request keeps the selected "
                        + "quotation's lines until it is issued; amend it after issue to change them");
            }
            lines = lines(details.lines(), current.lines());
            List<UUID> kept = lines.stream().map(PurchaseOrder.Line::id).toList();
            removed = current.lines().stream().map(PurchaseOrder.Line::id).filter(id -> !kept.contains(id)).toList();
            Map<UUID, PurchaseOrder.Line> before = current.lines().stream()
                    .collect(Collectors.toMap(PurchaseOrder.Line::id, Function.identity()));
            for (UUID id : removed) {
                if (before.get(id).receivedQty().signum() > 0) {
                    throw ProcurementException.orderTransition("Line " + before.get(id).lineNo()
                            + " has received quantity and cannot be removed");
                }
            }
            for (PurchaseOrder.Line line : lines) {
                PurchaseOrder.Line old = before.get(line.id());
                if (old != null && line.qty().compareTo(old.qty()) < 0 && line.qty().compareTo(old.receivedQty()) < 0) {
                    throw ProcurementException.orderTransition("Line " + line.lineNo()
                            + " cannot go below the " + old.receivedQty().toPlainString() + " already received");
                }
            }
        }
        LocalDate orderDate = details.orderDate() != null ? details.orderDate() : current.orderDate();
        checkDates(orderDate, details.expectedDelivery());
        orders.replaceDraft(new PurchaseOrder(current.id(), tenantId, current.number(), current.vendorId(), null,
                current.requestId(), current.requestRevisionId(), current.quotationId(), orderDate,
                details.expectedDelivery(), PurchaseRequestService.blankToNull(details.deliveryTerms()),
                PurchaseRequestService.blankToNull(details.paymentTerms()), amount(lines), gst(lines),
                amount(lines) + gst(lines), current.status(), current.revision(), current.issuedRevision(),
                current.createdBy(), current.createdAt(), null, null, null, null, null, null, current.version(), lines),
                removed, PurchaseRequestService.now());
        return orders.find(orderId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public OrderView get(UUID tenantId, UUID orderId) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder order = orders.find(orderId).orElseThrow(ProcurementException::orderNotFound);
        return new OrderView(order, orders.revisions(orderId));
    }

    @Transactional(readOnly = true)
    public List<PurchaseOrder> page(UUID tenantId, PurchaseOrderStatus status, UUID requestId, int page, int size) {
        tenantSql.setTenant(tenantId);
        return orders.page(status, requestId, page * size, size);
    }

    @Transactional(readOnly = true)
    public PurchaseOrderRevision revision(UUID tenantId, UUID orderId, int revision) {
        tenantSql.setTenant(tenantId);
        orders.find(orderId).orElseThrow(ProcurementException::orderNotFound);
        return orders.revision(orderId, revision).orElseThrow(ProcurementException::orderRevisionNotFound);
    }

    /** Freezes the draft's terms and opens its approval round for the order's total including GST. */
    @Transactional
    public PurchaseOrder submit(UUID tenantId, UUID submitterId, UUID orderId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder order = draftForUpdate(orderId, expectedVersion);
        activeVendor(order.vendorId());
        ProcurementTerms.Frozen terms = OrderTerms.freeze(jsonMapper, order);
        ApprovalRound round = approvals.open(tenantId, SUBJECT_TYPE, orderId, terms.digest(), order.totalMinor(),
                submitterId);
        orders.insertRevision(tenantId, new PurchaseOrderRevision(UUID.randomUUID(), orderId, order.revision(),
                order.issuedRevision() != null, terms.json(), terms.digest(), order.totalMinor(), submitterId,
                PurchaseRequestService.now(), round.id(), round.policyId(), round.policyVersion(),
                PurchaseRequestRevision.Outcome.PENDING, null, null, null));
        orders.updateStatus(orderId, PurchaseOrderStatus.DRAFT, PurchaseOrderStatus.SUBMITTED);
        PurchaseOrder submitted = orders.find(orderId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_SUBMITTED,
                event(submitted, round.id())));
        return submitted;
    }

    /**
     * Returns an issued order to draft as the next revision so its terms can change; the amended terms
     * need approval again. Refused while a receipt waits for over-receipt approval.
     */
    @Transactional
    public PurchaseOrder amend(UUID tenantId, UUID orderId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        if (!order.status().issued()) {
            throw ProcurementException.orderTransition(
                    "The purchase order is " + order.status().name().toLowerCase() + "; only an issued order is amended");
        }
        requireVersion(order, expectedVersion);
        requireNoPendingReceipt(orderId);
        orders.returnToDraft(orderId, order.status());
        PurchaseOrder amending = orders.find(orderId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_AMENDMENT_STARTED,
                event(amending, null)));
        return amending;
    }

    /**
     * Cancels an order that has received nothing: a draft, one waiting for approval (its round is
     * closed) or an issued one. An order with recorded receipts is closed instead, and one with vendor
     * bills that are not cancelled stays.
     */
    @Transactional
    public PurchaseOrder cancel(UUID tenantId, UUID actorId, UUID orderId, long expectedVersion, String reason) {
        tenantSql.setTenant(tenantId);
        String why = reason(reason);
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        if (order.status() == PurchaseOrderStatus.CANCELLED || order.status() == PurchaseOrderStatus.CLOSED) {
            throw ProcurementException.orderTransition(
                    "The purchase order is already " + order.status().name().toLowerCase());
        }
        requireVersion(order, expectedVersion);
        requireNoPendingReceipt(orderId);
        if (order.lines().stream().anyMatch(line -> line.receivedQty().signum() > 0)) {
            throw ProcurementException.orderTransition("Goods were received against the purchase order; close it");
        }
        if (orders.billedMinor(orderId) > 0) {
            throw ProcurementException.orderTransition(
                    "The purchase order has vendor bills that are not cancelled; cancel them first");
        }
        Instant now = PurchaseRequestService.now();
        if (order.status() == PurchaseOrderStatus.SUBMITTED) {
            PurchaseOrderRevision pending = orders.pendingRevision(orderId).orElseThrow();
            orders.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.CANCELLED, actorId, now, null);
            approvals.close(tenantId, SUBJECT_TYPE, orderId);
        }
        orders.cancel(orderId, actorId, now, why);
        PurchaseOrder cancelled = orders.find(orderId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_CANCELLED, event(cancelled, null)));
        return cancelled;
    }

    /** Closes an issued order, received in full or short: nothing more is received against it. */
    @Transactional
    public PurchaseOrder close(UUID tenantId, UUID actorId, UUID orderId, long expectedVersion, String reason) {
        tenantSql.setTenant(tenantId);
        String why = reason(reason);
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        if (!order.status().issued()) {
            throw ProcurementException.orderTransition(
                    "The purchase order is " + order.status().name().toLowerCase() + "; only an issued order is closed");
        }
        requireVersion(order, expectedVersion);
        requireNoPendingReceipt(orderId);
        orders.close(orderId, actorId, PurchaseRequestService.now(), why);
        PurchaseOrder closed = orders.find(orderId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_CLOSED, event(closed, null)));
        return closed;
    }

    /**
     * A decision on the order's round from the approvals inbox. The person who raised or submitted the
     * order cannot decide, and the live terms must still be the ones the round was opened for. The last
     * approval is refused, and nothing of it kept, when the order's vendor bills that are not cancelled
     * already come to more than the new total.
     */
    @Transactional
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision,
            String reason) {
        tenantSql.setTenant(tenantId);
        PurchaseOrder order = orders.findForUpdate(round.subjectId()).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Purchase order not found"));
        PurchaseOrderRevision pending = orders.pendingRevision(order.id()).orElse(null);
        if (order.status() != PurchaseOrderStatus.SUBMITTED || pending == null
                || !pending.approvalRoundId().equals(round.id())) {
            throw new ApprovalConflictException("The purchase order is not waiting for this approval round");
        }
        if (deciderId.equals(order.createdBy()) || deciderId.equals(pending.submittedBy())) {
            throw new ApprovalConflictException(
                    "The person who raised or submitted the purchase order cannot decide on it");
        }
        String live = OrderTerms.freeze(jsonMapper, order).digest();
        if (!live.equals(round.subjectDigest()) || !live.equals(pending.termsDigest())) {
            throw new ApprovalConflictException("The purchase order's terms no longer match the approval round");
        }
        ApprovalRound after = approvals.record(tenantId, round.id(), deciderId, decision, reason);
        if (after.status() == ApprovalRoundStatus.APPROVED) {
            long billed = orders.billedMinor(order.id());
            if (billed > order.totalMinor()) {
                throw new ApprovalConflictException("The purchase order's vendor bills already come to " + billed
                        + " paise, more than the amended total of " + order.totalMinor()
                        + "; cancel bills or reject the amendment");
            }
            orders.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.APPROVED, deciderId,
                    PurchaseRequestService.now(), null);
            orders.issue(order.id(), receivedStatus(order));
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_ISSUED,
                    event(orders.find(order.id()).orElseThrow(), round.id())));
        } else if (after.status() == ApprovalRoundStatus.REJECTED) {
            orders.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.REJECTED, deciderId,
                    PurchaseRequestService.now(), reason.strip());
            orders.returnToDraft(order.id(), PurchaseOrderStatus.SUBMITTED);
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_ORDER_RETURNED,
                    event(orders.find(order.id()).orElseThrow(), round.id())));
        }
    }

    // ---- shared with goods receipts ------------------------------------------------------------------

    /** The order's status from what has been received: none, some, or every line in full. */
    static PurchaseOrderStatus receivedStatus(PurchaseOrder order) {
        boolean all = order.lines().stream().allMatch(line -> line.receivedQty().compareTo(line.qty()) >= 0);
        boolean any = order.lines().stream().anyMatch(line -> line.receivedQty().signum() > 0);
        return all ? PurchaseOrderStatus.RECEIVED : any ? PurchaseOrderStatus.PART_RECEIVED : PurchaseOrderStatus.ISSUED;
    }

    /** After a receipt counts or stops counting: moves the issued order to the status its quantities give. */
    void refreshReceivedStatus(UUID orderId) {
        PurchaseOrder order = orders.find(orderId).orElseThrow();
        PurchaseOrderStatus next = receivedStatus(order);
        if (order.status().issued() && order.status() != next) {
            orders.updateStatus(orderId, order.status(), next);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private PurchaseOrder draftForUpdate(UUID orderId, long expectedVersion) {
        PurchaseOrder order = orders.findForUpdate(orderId).orElseThrow(ProcurementException::orderNotFound);
        if (order.status() != PurchaseOrderStatus.DRAFT) {
            throw ProcurementException.orderTransition(
                    "The purchase order is " + order.status().name().toLowerCase() + "; only a draft changes");
        }
        requireVersion(order, expectedVersion);
        return order;
    }

    private void requireNoPendingReceipt(UUID orderId) {
        if (receipts.pendingForOrder(orderId)) {
            throw ProcurementException.orderTransition("A goods receipt of the order waits for over-receipt approval");
        }
    }

    private Vendor activeVendor(UUID vendorId) {
        Vendor vendor = vendors.find(vendorId).orElseThrow(ProcurementException::vendorNotFound);
        if (!vendor.active()) {
            throw ProcurementException.orderTransition("The vendor is inactive");
        }
        return vendor;
    }

    static void requireVersion(PurchaseOrder order, long expectedVersion) {
        if (order.version() != expectedVersion) {
            throw ProcurementException.staleVersion("purchase order", order.version());
        }
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw ProcurementException.invalidOrder("reason must contain between 1 and 500 characters");
        }
        return reason.strip();
    }

    private static void checkDates(LocalDate orderDate, LocalDate expectedDelivery) {
        if (expectedDelivery != null && expectedDelivery.isBefore(orderDate)) {
            throw ProcurementException.invalidOrder("expectedDelivery cannot be before orderDate");
        }
    }

    /** The new lines in order; an id must name one of the {@code current} lines, at most once. */
    private static List<PurchaseOrder.Line> lines(List<LineDetails> details, List<PurchaseOrder.Line> current) {
        if (details.isEmpty() || details.size() > PurchaseRequestService.MAX_LINES) {
            throw ProcurementException.invalidOrder(
                    "A purchase order needs between 1 and " + PurchaseRequestService.MAX_LINES + " lines");
        }
        Map<UUID, PurchaseOrder.Line> before = current.stream()
                .collect(Collectors.toMap(PurchaseOrder.Line::id, Function.identity()));
        List<PurchaseOrder.Line> lines = new ArrayList<>();
        for (int index = 0; index < details.size(); index++) {
            LineDetails line = Objects.requireNonNull(details.get(index));
            UUID id = line.id();
            if (id != null && !before.containsKey(id)) {
                throw ProcurementException.invalidOrder("Line " + (index + 1) + " names an id that is not a current "
                        + "line of the purchase order; leave id empty for a new line");
            }
            if (id != null && lines.stream().anyMatch(other -> other.id().equals(id))) {
                throw ProcurementException.invalidOrder("Line id " + id + " appears more than once");
            }
            BigDecimal qty;
            try {
                qty = PurchaseRequestService.quantity(line.qty());
            } catch (ProcurementException exception) {
                throw ProcurementException.invalidOrder(exception.getMessage());
            }
            long taxable = PurchaseRequest.amount(qty, line.rateMinor()) - line.discountMinor();
            if (taxable < 0) {
                throw ProcurementException.invalidOrder("A line's discount cannot be more than its amount");
            }
            if (line.igstMinor() > 0 && (line.cgstMinor() > 0 || line.sgstMinor() > 0)) {
                throw ProcurementException.invalidOrder("A line has CGST and SGST, or IGST, never both");
            }
            long lineGst = Math.addExact(Math.addExact(line.cgstMinor(), line.sgstMinor()), line.igstMinor());
            PurchaseOrder.Line old = id == null ? null : before.get(id);
            lines.add(new PurchaseOrder.Line(id != null ? id : UUID.randomUUID(), index + 1,
                    old == null ? null : old.requestLineId(), line.description().strip(),
                    PurchaseRequestService.blankToNull(line.hsnSac()), qty, line.uom().strip(), line.rateMinor(),
                    line.discountMinor(), taxable, line.cgstMinor(), line.sgstMinor(), line.igstMinor(),
                    taxable + lineGst, old == null ? BigDecimal.ZERO.setScale(3) : old.receivedQty()));
        }
        return lines;
    }

    private static long amount(List<PurchaseOrder.Line> lines) {
        return lines.stream().mapToLong(PurchaseOrder.Line::taxableMinor).reduce(0, Math::addExact);
    }

    private static long gst(List<PurchaseOrder.Line> lines) {
        return lines.stream().mapToLong(PurchaseOrder.Line::gstMinor).reduce(0, Math::addExact);
    }

    private ObjectNode event(PurchaseOrder order, UUID roundId) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("orderId", order.id().toString())
                .put("number", order.number())
                .put("status", order.status().name())
                .put("revision", order.revision())
                .put("vendorId", order.vendorId().toString())
                .put("requestId", order.requestId() == null ? null : order.requestId().toString())
                .put("totalMinor", order.totalMinor());
        if (roundId != null) {
            payload.put("approvalRoundId", roundId.toString());
        }
        return payload;
    }
}
