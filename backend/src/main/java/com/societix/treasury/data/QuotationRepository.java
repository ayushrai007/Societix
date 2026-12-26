package com.societix.treasury.data;

import com.societix.treasury.domain.Quotation;
import com.societix.treasury.domain.QuotationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Vendor quotations of purchase requests and their lines (SOC-115). */
@Repository
public class QuotationRepository {

    private static final String COLUMNS = """
            quotation.id, quotation.tenant_id, quotation.request_id, quotation.vendor_id,
            vendor.display_name AS vendor_name, quotation.vendor_quote_ref, quotation.quote_date,
            quotation.valid_until, quotation.payment_terms, quotation.delivery_terms, quotation.document_id,
            quotation.amount_minor, quotation.gst_minor, quotation.total_minor, quotation.status,
            quotation.needs_reconfirmation, quotation.recorded_by, quotation.created_at, quotation.version
            FROM quotation
            JOIN vendor ON vendor.tenant_id = quotation.tenant_id AND vendor.id = quotation.vendor_id
            """;

    private final JdbcTemplate jdbc;

    public QuotationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts the quotation and its lines; a second quotation from the vendor throws a duplicate key. */
    public void insert(Quotation quotation) {
        jdbc.update("""
                INSERT INTO quotation (tenant_id, id, request_id, vendor_id, vendor_quote_ref, quote_date, valid_until,
                    payment_terms, delivery_terms, document_id, amount_minor, gst_minor, recorded_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, quotation.tenantId(), quotation.id(), quotation.requestId(), quotation.vendorId(),
                quotation.vendorQuoteRef(), quotation.quoteDate(), quotation.validUntil(), quotation.paymentTerms(),
                quotation.deliveryTerms(), quotation.documentId(), quotation.amountMinor(), quotation.gstMinor(),
                quotation.recordedBy(), Timestamp.from(quotation.createdAt()));
        insertLines(quotation);
    }

    /**
     * Replaces the terms and every line of a quotation whose request is a draft. The new lines price
     * current request lines, so the quotation no longer needs reconfirmation.
     */
    public void replace(Quotation quotation) {
        jdbc.update("""
                UPDATE quotation SET vendor_quote_ref = ?, quote_date = ?, valid_until = ?, payment_terms = ?,
                    delivery_terms = ?, document_id = ?, amount_minor = ?, gst_minor = ?, needs_reconfirmation = false
                WHERE id = ?
                """, quotation.vendorQuoteRef(), quotation.quoteDate(), quotation.validUntil(),
                quotation.paymentTerms(), quotation.deliveryTerms(), quotation.documentId(), quotation.amountMinor(),
                quotation.gstMinor(), quotation.id());
        jdbc.update("DELETE FROM quotation_line WHERE quotation_id = ?", quotation.id());
        insertLines(quotation);
    }

    private void insertLines(Quotation quotation) {
        for (Quotation.Line line : quotation.lines()) {
            jdbc.update("""
                    INSERT INTO quotation_line (tenant_id, quotation_id, line_no, request_line_id, description, hsn_sac,
                        qty, uom, rate_minor, discount_minor, cgst_minor, sgst_minor, igst_minor)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, quotation.tenantId(), quotation.id(), line.lineNo(), line.requestLineId(), line.description(),
                    line.hsnSac(), line.qty(), line.uom(), line.rateMinor(), line.discountMinor(), line.cgstMinor(),
                    line.sgstMinor(), line.igstMinor());
        }
    }

    public void updateStatus(UUID quotationId, QuotationStatus status) {
        jdbc.update("UPDATE quotation SET status = ? WHERE id = ?", status.name(), quotationId);
    }

    /** The maker confirmed that the vendor's prices still stand for the request's current lines. */
    public void reconfirm(UUID quotationId) {
        jdbc.update("UPDATE quotation SET needs_reconfirmation = false WHERE id = ? AND needs_reconfirmation",
                quotationId);
    }

    public Optional<Quotation> find(UUID requestId, UUID quotationId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " WHERE quotation.request_id = ? AND quotation.id = ?",
                (row, index) -> map(row), requestId, quotationId)).stream().findFirst();
    }

    public Optional<Quotation> findForUpdate(UUID requestId, UUID quotationId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " WHERE quotation.request_id = ? AND quotation.id = ? "
                + "FOR UPDATE OF quotation", (row, index) -> map(row), requestId, quotationId)).stream().findFirst();
    }

    /** Every quotation of the request, oldest first, with its lines. */
    public List<Quotation> forRequest(UUID requestId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " WHERE quotation.request_id = ? "
                + "ORDER BY quotation.created_at, quotation.id", (row, index) -> map(row), requestId));
    }

    private List<Quotation> withLines(List<Quotation> quotations) {
        if (quotations.isEmpty()) {
            return quotations;
        }
        Map<UUID, List<Quotation.Line>> lines = new LinkedHashMap<>();
        quotations.forEach(quotation -> lines.put(quotation.id(), new ArrayList<>()));
        jdbc.query("""
                SELECT line.quotation_id, line.line_no, line.request_line_id, priced.line_no AS request_line_no,
                    line.description, line.hsn_sac, line.qty, line.uom, line.rate_minor, line.discount_minor,
                    line.taxable_minor, line.cgst_minor, line.sgst_minor, line.igst_minor, line.line_total_minor
                FROM quotation_line line
                LEFT JOIN purchase_request_line priced
                    ON priced.tenant_id = line.tenant_id AND priced.id = line.request_line_id
                WHERE line.quotation_id IN (SELECT id FROM quotation WHERE request_id = ?)
                ORDER BY line.quotation_id, line.line_no
                """, row -> {
                    List<Quotation.Line> found = lines.get(row.getObject("quotation_id", UUID.class));
                    if (found == null) {
                        return;
                    }
                    found.add(new Quotation.Line(
                            row.getInt("line_no"),
                            row.getObject("request_line_id", UUID.class),
                            row.getObject("request_line_no", Integer.class),
                            row.getString("description"),
                            row.getString("hsn_sac"),
                            row.getBigDecimal("qty"),
                            row.getString("uom"),
                            row.getLong("rate_minor"),
                            row.getLong("discount_minor"),
                            row.getLong("taxable_minor"),
                            row.getLong("cgst_minor"),
                            row.getLong("sgst_minor"),
                            row.getLong("igst_minor"),
                            row.getLong("line_total_minor")));
                }, quotations.getFirst().requestId());
        return quotations.stream().map(quotation -> quotation.withLines(lines.get(quotation.id()))).toList();
    }

    private static Quotation map(ResultSet row) throws SQLException {
        Timestamp created = row.getTimestamp("created_at");
        return new Quotation(
                row.getObject("id", UUID.class),
                row.getObject("tenant_id", UUID.class),
                row.getObject("request_id", UUID.class),
                row.getObject("vendor_id", UUID.class),
                row.getString("vendor_name"),
                row.getString("vendor_quote_ref"),
                row.getObject("quote_date", LocalDate.class),
                row.getObject("valid_until", LocalDate.class),
                row.getString("payment_terms"),
                row.getString("delivery_terms"),
                row.getObject("document_id", UUID.class),
                row.getLong("amount_minor"),
                row.getLong("gst_minor"),
                row.getLong("total_minor"),
                QuotationStatus.valueOf(row.getString("status")),
                row.getBoolean("needs_reconfirmation"),
                row.getObject("recorded_by", UUID.class),
                created.toInstant(),
                row.getLong("version"),
                List.of());
    }
}
