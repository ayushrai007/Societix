package com.societix.treasury.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.GoodsReceipt;
import com.societix.treasury.domain.GoodsReceiptStatus;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseOrder;
import com.societix.treasury.domain.PurchaseOrderRevision;
import com.societix.treasury.domain.PurchaseOrderStatus;
import com.societix.treasury.internal.GoodsReceiptService;
import com.societix.treasury.internal.PurchaseOrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Purchase orders and goods receipts (SOC-115 part 2). Makers raise an order from an approved purchase
 * request or standalone, submit it and record receipts; approval of an order (subject
 * {@code PURCHASE_ORDER}) and of an over-receipt (subject {@code GOODS_RECEIPT}) runs through the
 * approvals inbox (SOC-114). See docs/api/procurement.md.
 */
@RestController
public class PurchaseOrderController {

    private static final String MAKERS = "hasAnyRole('TREASURER', 'SECRETARY', 'ACCOUNTANT')";
    private static final String READERS =
            "hasAnyRole('TREASURER', 'SECRETARY', 'ACCOUNTANT', 'COMMITTEE_MEMBER', 'AUDITOR')";
    private static final int MAX_SIZE = 100;

    private final PurchaseOrderService orders;
    private final GoodsReceiptService receipts;
    private final IdempotentCommands idempotent;
    private final JsonMapper jsonMapper;

    public PurchaseOrderController(PurchaseOrderService orders, GoodsReceiptService receipts,
            IdempotentCommands idempotent, JsonMapper jsonMapper) {
        this.orders = orders;
        this.receipts = receipts;
        this.idempotent = idempotent;
        this.jsonMapper = jsonMapper;
    }

    // ---- request bodies --------------------------------------------------------------------------------

    /** {@code id} keeps a current line (and the receipts against it); leave it empty for a new line. */
    public record OrderLine(
            UUID id,
            @NotBlank @Size(max = 500) String description,
            @Pattern(regexp = "^[0-9]{4,8}$") String hsnSac,
            @NotNull @Positive BigDecimal qty,
            @NotBlank @Size(max = 20) String uom,
            @PositiveOrZero long rateMinor,
            @PositiveOrZero long discountMinor,
            @PositiveOrZero long cgstMinor,
            @PositiveOrZero long sgstMinor,
            @PositiveOrZero long igstMinor) {

        PurchaseOrderService.LineDetails details() {
            return new PurchaseOrderService.LineDetails(id, description, hsnSac, qty, uom, rateMinor, discountMinor,
                    cgstMinor, sgstMinor, igstMinor);
        }
    }

    /** {@code requestId} for an order from an approved request; otherwise {@code vendorId} and lines. */
    public record RaiseOrder(
            UUID requestId,
            UUID vendorId,
            LocalDate orderDate,
            LocalDate expectedDelivery,
            @Size(max = 500) String deliveryTerms,
            @Size(max = 500) String paymentTerms,
            @Size(max = 100) List<@Valid @NotNull OrderLine> lines) {

        PurchaseOrderService.OrderDetails details() {
            return new PurchaseOrderService.OrderDetails(orderDate, expectedDelivery, deliveryTerms, paymentTerms,
                    lines == null ? null : lines.stream().map(OrderLine::details).toList());
        }
    }

    public record UpdateOrder(
            @NotNull Long expectedVersion,
            LocalDate orderDate,
            LocalDate expectedDelivery,
            @Size(max = 500) String deliveryTerms,
            @Size(max = 500) String paymentTerms,
            @Size(max = 100) List<@Valid @NotNull OrderLine> lines) {

        PurchaseOrderService.OrderDetails details() {
            return new PurchaseOrderService.OrderDetails(orderDate, expectedDelivery, deliveryTerms, paymentTerms,
                    lines == null ? null : lines.stream().map(OrderLine::details).toList());
        }
    }

    public record VersionedCommand(@NotNull Long expectedVersion) {}

    public record ReasonedCommand(@NotNull Long expectedVersion, @NotBlank @Size(max = 500) String reason) {}

    public record ReceiptLine(UUID orderLineId, @Positive @Max(100) Integer orderLineNo, @NotNull @Positive BigDecimal qty) {}

    public record RecordReceipt(
            @NotNull Long expectedOrderVersion,
            LocalDate receivedOn,
            @Size(max = 500) String note,
            @NotEmpty @Size(max = 100) List<@Valid @NotNull ReceiptLine> lines) {

        GoodsReceiptService.ReceiptDetails details() {
            return new GoodsReceiptService.ReceiptDetails(receivedOn, note, lines.stream()
                    .map(line -> new GoodsReceiptService.LineDetails(line.orderLineId(), line.orderLineNo(), line.qty()))
                    .toList());
        }
    }

    // ---- responses ---------------------------------------------------------------------------------------

    public record OrderLineResponse(
            UUID id, int lineNo, UUID requestLineId, String description, String hsnSac, BigDecimal qty, String uom,
            long rateMinor, long discountMinor, long taxableMinor, long cgstMinor, long sgstMinor, long igstMinor,
            long lineTotalMinor, BigDecimal receivedQty, BigDecimal remainingQty) {

        static OrderLineResponse from(PurchaseOrder.Line line) {
            return new OrderLineResponse(line.id(), line.lineNo(), line.requestLineId(), line.description(),
                    line.hsnSac(), line.qty(), line.uom(), line.rateMinor(), line.discountMinor(), line.taxableMinor(),
                    line.cgstMinor(), line.sgstMinor(), line.igstMinor(), line.lineTotalMinor(), line.receivedQty(),
                    line.remainingQty());
        }
    }

    public record RevisionSummary(
            int revision, boolean amendment, String outcome, long amountMinor, UUID approvalRoundId, int policyVersion,
            UUID submittedBy, Instant submittedAt, UUID decidedBy, Instant decidedAt, String decisionReason) {

        static RevisionSummary from(PurchaseOrderRevision revision) {
            return new RevisionSummary(revision.revision(), revision.amendment(), revision.outcome().name(),
                    revision.amountMinor(), revision.approvalRoundId(), revision.policyVersion(),
                    revision.submittedBy(), revision.submittedAt(), revision.decidedBy(), revision.decidedAt(),
                    revision.decisionReason());
        }
    }

    public record PurchaseOrderResponse(
            UUID id,
            int number,
            UUID vendorId,
            String vendorName,
            UUID requestId,
            UUID requestRevisionId,
            UUID quotationId,
            LocalDate orderDate,
            LocalDate expectedDelivery,
            String deliveryTerms,
            String paymentTerms,
            long amountMinor,
            long gstMinor,
            long totalMinor,
            PurchaseOrderStatus status,
            int revision,
            Integer issuedRevision,
            UUID createdBy,
            Instant createdAt,
            UUID cancelledBy,
            Instant cancelledAt,
            String cancelReason,
            UUID closedBy,
            Instant closedAt,
            String closeReason,
            long version,
            List<OrderLineResponse> lines,
            List<RevisionSummary> revisions) {

        static PurchaseOrderResponse from(PurchaseOrder order, List<PurchaseOrderRevision> revisions) {
            return new PurchaseOrderResponse(order.id(), order.number(), order.vendorId(), order.vendorName(),
                    order.requestId(), order.requestRevisionId(), order.quotationId(), order.orderDate(),
                    order.expectedDelivery(), order.deliveryTerms(), order.paymentTerms(), order.amountMinor(),
                    order.gstMinor(), order.totalMinor(), order.status(), order.revision(), order.issuedRevision(),
                    order.createdBy(), order.createdAt(), order.cancelledBy(), order.cancelledAt(), order.cancelReason(),
                    order.closedBy(), order.closedAt(), order.closeReason(), order.version(),
                    order.lines().stream().map(OrderLineResponse::from).toList(),
                    revisions == null ? List.of() : revisions.stream().map(RevisionSummary::from).toList());
        }
    }

    public record PurchaseOrderPage(List<PurchaseOrderResponse> items, int page, int size) {}

    public record RevisionResponse(
            UUID orderId,
            int revision,
            boolean amendment,
            JsonNode terms,
            String termsDigest,
            long amountMinor,
            UUID submittedBy,
            Instant submittedAt,
            UUID approvalRoundId,
            UUID policyId,
            int policyVersion,
            String outcome,
            UUID decidedBy,
            Instant decidedAt,
            String decisionReason) {}

    public record ReceiptResponse(
            UUID id,
            int number,
            UUID orderId,
            LocalDate receivedOn,
            String note,
            GoodsReceiptStatus status,
            long excessMinor,
            UUID approvalRoundId,
            Integer policyVersion,
            UUID decidedBy,
            Instant decidedAt,
            String decisionReason,
            UUID recordedBy,
            Instant createdAt,
            UUID reversedBy,
            Instant reversedAt,
            String reverseReason,
            long version,
            List<GoodsReceipt.Line> lines) {

        static ReceiptResponse from(GoodsReceipt receipt) {
            return new ReceiptResponse(receipt.id(), receipt.number(), receipt.orderId(), receipt.receivedOn(),
                    receipt.note(), receipt.status(), receipt.excessMinor(), receipt.approvalRoundId(),
                    receipt.policyVersion(), receipt.decidedBy(), receipt.decidedAt(), receipt.decisionReason(),
                    receipt.recordedBy(), receipt.createdAt(), receipt.reversedBy(), receipt.reversedAt(),
                    receipt.reverseReason(), receipt.version(), receipt.lines());
        }
    }

    public record ReceiptList(List<ReceiptResponse> items, String nextCursor) {}

    // ---- orders ------------------------------------------------------------------------------------------

    @PostMapping("/api/v1/purchase-orders")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseOrderResponse> raise(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RaiseOrder body) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = user(jwt);
        if ((body.requestId() == null) == (body.vendorId() == null)) {
            throw ProcurementException.invalidOrder(
                    "Name requestId for an order from a purchase request, or vendorId for a standalone order");
        }
        return idempotent.run(tenant, "POST /api/v1/purchase-orders", idempotencyKey, List.of(maker, body),
                PurchaseOrderResponse.class, () -> {
                    PurchaseOrder order = body.requestId() != null
                            ? orders.fromRequest(tenant, maker, body.requestId(), body.details())
                            : orders.standalone(tenant, maker, body.vendorId(), body.details());
                    return ResponseEntity.created(URI.create("/api/v1/purchase-orders/" + order.id()))
                            .body(PurchaseOrderResponse.from(order, List.of()));
                });
    }

    @GetMapping("/api/v1/purchase-orders")
    @PreAuthorize(READERS)
    public PurchaseOrderPage list(
            @RequestParam(required = false) PurchaseOrderStatus status,
            @RequestParam(required = false) UUID requestId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw ProcurementException.invalidOrder(
                    "page must not be negative and size must be between 1 and " + MAX_SIZE);
        }
        return new PurchaseOrderPage(orders.page(RequestTenantContext.require(), status, requestId, page, size)
                .stream().map(order -> PurchaseOrderResponse.from(order, null)).toList(), page, size);
    }

    @GetMapping("/api/v1/purchase-orders/{orderId}")
    @PreAuthorize(READERS)
    public PurchaseOrderResponse get(@PathVariable UUID orderId) {
        PurchaseOrderService.OrderView view = orders.get(RequestTenantContext.require(), orderId);
        return PurchaseOrderResponse.from(view.order(), view.revisions());
    }

    @PutMapping("/api/v1/purchase-orders/{orderId}")
    @PreAuthorize(MAKERS)
    public PurchaseOrderResponse update(@PathVariable UUID orderId, @Valid @RequestBody UpdateOrder body) {
        UUID tenant = RequestTenantContext.require();
        orders.update(tenant, orderId, body.expectedVersion(), body.details());
        return get(orderId);
    }

    @PostMapping("/api/v1/purchase-orders/{orderId}/submit")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseOrderResponse> submit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody VersionedCommand body) {
        UUID tenant = RequestTenantContext.require();
        UUID submitter = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/submit", idempotencyKey,
                List.of(submitter, orderId, body.expectedVersion()), PurchaseOrderResponse.class, () -> {
                    orders.submit(tenant, submitter, orderId, body.expectedVersion());
                    return ResponseEntity.ok(get(orderId));
                });
    }

    @PostMapping("/api/v1/purchase-orders/{orderId}/amend")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseOrderResponse> amend(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody VersionedCommand body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/amend", idempotencyKey,
                List.of(actor, orderId, body.expectedVersion()), PurchaseOrderResponse.class, () -> {
                    orders.amend(tenant, orderId, body.expectedVersion());
                    return ResponseEntity.ok(get(orderId));
                });
    }

    @PostMapping("/api/v1/purchase-orders/{orderId}/cancel")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseOrderResponse> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ReasonedCommand body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/cancel", idempotencyKey,
                List.of(actor, orderId, body.expectedVersion(), body.reason()), PurchaseOrderResponse.class, () -> {
                    orders.cancel(tenant, actor, orderId, body.expectedVersion(), body.reason());
                    return ResponseEntity.ok(get(orderId));
                });
    }

    @PostMapping("/api/v1/purchase-orders/{orderId}/close")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseOrderResponse> close(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ReasonedCommand body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/close", idempotencyKey,
                List.of(actor, orderId, body.expectedVersion(), body.reason()), PurchaseOrderResponse.class, () -> {
                    orders.close(tenant, actor, orderId, body.expectedVersion(), body.reason());
                    return ResponseEntity.ok(get(orderId));
                });
    }

    @GetMapping("/api/v1/purchase-orders/{orderId}/revisions/{revision}")
    @PreAuthorize(READERS)
    public RevisionResponse revision(@PathVariable UUID orderId, @PathVariable int revision) {
        PurchaseOrderRevision found = orders.revision(RequestTenantContext.require(), orderId, revision);
        return new RevisionResponse(found.orderId(), found.revision(), found.amendment(),
                jsonMapper.readTree(found.termsJson()), found.termsDigest(), found.amountMinor(), found.submittedBy(),
                found.submittedAt(), found.approvalRoundId(), found.policyId(), found.policyVersion(),
                found.outcome().name(), found.decidedBy(), found.decidedAt(), found.decisionReason());
    }

    // ---- goods receipts ------------------------------------------------------------------------------------

    @PostMapping("/api/v1/purchase-orders/{orderId}/receipts")
    @PreAuthorize(MAKERS)
    public ResponseEntity<ReceiptResponse> recordReceipt(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RecordReceipt body) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/receipts", idempotencyKey,
                List.of(maker, orderId, body), ReceiptResponse.class, () -> {
                    GoodsReceipt receipt = receipts.record(tenant, maker, orderId, body.expectedOrderVersion(),
                            body.details());
                    return ResponseEntity.created(URI.create(
                                    "/api/v1/purchase-orders/" + orderId + "/receipts/" + receipt.id()))
                            .body(ReceiptResponse.from(receipt));
                });
    }

    @GetMapping("/api/v1/purchase-orders/{orderId}/receipts")
    @PreAuthorize(READERS)
    public ReceiptList receipts(@PathVariable UUID orderId) {
        return new ReceiptList(receipts.list(RequestTenantContext.require(), orderId).stream()
                .map(ReceiptResponse::from).toList(), null);
    }

    @GetMapping("/api/v1/purchase-orders/{orderId}/receipts/{receiptId}")
    @PreAuthorize(READERS)
    public ReceiptResponse receipt(@PathVariable UUID orderId, @PathVariable UUID receiptId) {
        return ReceiptResponse.from(receipts.get(RequestTenantContext.require(), orderId, receiptId));
    }

    @PostMapping("/api/v1/purchase-orders/{orderId}/receipts/{receiptId}/reverse")
    @PreAuthorize(MAKERS)
    public ResponseEntity<ReceiptResponse> reverseReceipt(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @PathVariable UUID receiptId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ReasonedCommand body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-orders/{id}/receipts/{receiptId}/reverse",
                idempotencyKey, List.of(actor, orderId, receiptId, body.expectedVersion(), body.reason()),
                ReceiptResponse.class, () -> ResponseEntity.ok(ReceiptResponse.from(receipts.reverse(tenant, actor,
                        orderId, receiptId, body.expectedVersion(), body.reason()))));
    }

    private static UUID user(Jwt jwt) {
        if (jwt == null) {
            throw new PayoutAuthorizationException();
        }
        Object value = jwt.getClaims().get("userId");
        try {
            return value instanceof UUID id ? id : UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw new PayoutAuthorizationException();
        }
    }
}
