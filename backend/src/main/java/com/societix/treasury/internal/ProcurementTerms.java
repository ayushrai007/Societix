package com.societix.treasury.internal;

import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.Quotation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The commercial terms a submission freezes (SOC-115): the request's header and lines, every quotation
 * with its lines and status, the selected quotation and the quotation minimum that applied. Fields are
 * written in a fixed order, so the same terms always give the same SHA-256, which is the approval
 * round's subject digest.
 */
final class ProcurementTerms {

    private ProcurementTerms() {}

    record Frozen(String json, String digest) {}

    static Frozen freeze(JsonMapper mapper, PurchaseRequest request, List<Quotation> quotations, UUID selectedId,
            int minQuotations, long settingVersion) {
        ObjectNode terms = mapper.createObjectNode();
        terms.put("requestId", request.id().toString());
        terms.put("number", request.number());
        terms.put("revision", request.revision());
        terms.put("title", request.title());
        terms.put("kind", request.kind().name());
        terms.put("priority", request.priority().name());
        terms.put("neededBy", request.neededBy() == null ? null : request.neededBy().toString());
        terms.put("description", request.description());
        terms.put("estimatedMinor", request.estimatedMinor());
        ArrayNode lines = terms.putArray("lines");
        for (PurchaseRequest.Line line : request.lines()) {
            lines.addObject()
                    .put("lineId", line.id().toString())
                    .put("lineNo", line.lineNo())
                    .put("description", line.description())
                    .put("qty", line.qty().toPlainString())
                    .put("uom", line.uom())
                    .put("estRateMinor", line.estRateMinor())
                    .put("estAmountMinor", line.estAmountMinor())
                    .put("hsnSac", line.hsnSac());
        }
        ArrayNode quoted = terms.putArray("quotations");
        for (Quotation quotation : quotations) {
            ObjectNode node = quoted.addObject()
                    .put("quotationId", quotation.id().toString())
                    .put("vendorId", quotation.vendorId().toString())
                    .put("vendorQuoteRef", quotation.vendorQuoteRef())
                    .put("quoteDate", quotation.quoteDate().toString())
                    .put("validUntil", quotation.validUntil() == null ? null : quotation.validUntil().toString())
                    .put("paymentTerms", quotation.paymentTerms())
                    .put("deliveryTerms", quotation.deliveryTerms())
                    .put("documentId", quotation.documentId() == null ? null : quotation.documentId().toString())
                    .put("amountMinor", quotation.amountMinor())
                    .put("gstMinor", quotation.gstMinor())
                    .put("totalMinor", quotation.totalMinor())
                    .put("status", quotation.status().name())
                    .put("needsReconfirmation", quotation.needsReconfirmation());
            ArrayNode quotedLines = node.putArray("lines");
            for (Quotation.Line line : quotation.lines()) {
                quotedLines.addObject()
                        .put("lineNo", line.lineNo())
                        .put("requestLineId", line.requestLineId() == null ? null : line.requestLineId().toString())
                        .put("requestLineNo", line.requestLineNo())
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
                        .put("lineTotalMinor", line.lineTotalMinor());
            }
        }
        terms.put("selectedQuotationId", selectedId.toString());
        terms.put("minQuotations", minQuotations);
        terms.put("minQuotationsSettingVersion", settingVersion);
        String json = mapper.writeValueAsString(terms);
        return new Frozen(json, sha256(json));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
