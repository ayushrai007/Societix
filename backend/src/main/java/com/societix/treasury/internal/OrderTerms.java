package com.societix.treasury.internal;

import com.societix.treasury.domain.GoodsReceipt;
import com.societix.treasury.domain.PurchaseOrder;
import java.math.BigDecimal;
import java.math.RoundingMode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The approvable terms of a purchase order revision and of an over-receipt (SOC-115 part 2), written
 * in a fixed order so the same terms always give the same SHA-256, which is the approval round's
 * subject digest.
 */
final class OrderTerms {

    private OrderTerms() {}

    static ProcurementTerms.Frozen freeze(JsonMapper mapper, PurchaseOrder order) {
        ObjectNode terms = mapper.createObjectNode();
        terms.put("orderId", order.id().toString());
        terms.put("number", order.number());
        terms.put("revision", order.revision());
        terms.put("issuedRevision", order.issuedRevision());
        terms.put("vendorId", order.vendorId().toString());
        terms.put("requestId", text(order.requestId()));
        terms.put("requestRevisionId", text(order.requestRevisionId()));
        terms.put("quotationId", text(order.quotationId()));
        terms.put("orderDate", order.orderDate().toString());
        terms.put("expectedDelivery", order.expectedDelivery() == null ? null : order.expectedDelivery().toString());
        terms.put("deliveryTerms", order.deliveryTerms());
        terms.put("paymentTerms", order.paymentTerms());
        terms.put("amountMinor", order.amountMinor());
        terms.put("gstMinor", order.gstMinor());
        terms.put("totalMinor", order.totalMinor());
        ArrayNode lines = terms.putArray("lines");
        for (PurchaseOrder.Line line : order.lines()) {
            lines.addObject()
                    .put("lineId", line.id().toString())
                    .put("lineNo", line.lineNo())
                    .put("requestLineId", text(line.requestLineId()))
                    .put("description", line.description())
                    .put("hsnSac", line.hsnSac())
                    .put("qty", line.qty().toPlainString())
                    .put("uom", line.uom())
                    .put("rateMinor", line.rateMinor())
                    .put("discountMinor", line.discountMinor())
                    .put("taxableMinor", line.taxableMinor())
                    .put("cgstMinor", line.cgstMinor())
                    .put("sgstMinor", line.sgstMinor())
                    .put("igstMinor", line.igstMinor())
                    .put("lineTotalMinor", line.lineTotalMinor())
                    .put("receivedQty", line.receivedQty().toPlainString());
        }
        String json = mapper.writeValueAsString(terms);
        return new ProcurementTerms.Frozen(json, ProcurementTerms.sha256(json));
    }

    /** The over-receipt an approver decides on: the receipt's lines and what remained on each. */
    static String receiptDigest(JsonMapper mapper, GoodsReceipt receipt, int orderRevision) {
        ObjectNode terms = mapper.createObjectNode();
        terms.put("receiptId", receipt.id().toString());
        terms.put("orderId", receipt.orderId().toString());
        terms.put("orderRevision", orderRevision);
        terms.put("receivedOn", receipt.receivedOn().toString());
        terms.put("note", receipt.note());
        terms.put("excessMinor", receipt.excessMinor());
        ArrayNode lines = terms.putArray("lines");
        for (GoodsReceipt.Line line : receipt.lines()) {
            lines.addObject()
                    .put("orderLineId", line.orderLineId().toString())
                    .put("qty", scaled(line.qty()))
                    .put("remainingBefore", scaled(line.remainingBefore()));
        }
        return ProcurementTerms.sha256(mapper.writeValueAsString(terms));
    }

    /** The value, including GST, of {@code excessQty} of the line: {@code round(excess x lineTotal / qty)}. */
    static long excessValue(PurchaseOrder.Line line, BigDecimal excessQty) {
        return excessQty.multiply(BigDecimal.valueOf(line.lineTotalMinor()))
                .divide(line.qty(), 0, RoundingMode.HALF_UP).longValueExact();
    }

    private static String scaled(BigDecimal value) {
        return value.setScale(3, RoundingMode.UNNECESSARY).toPlainString();
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }
}
