package com.societix.treasury.data;

import com.societix.treasury.domain.PurchaseOrder;
import com.societix.treasury.domain.PurchaseOrderRevision;
import com.societix.treasury.domain.PurchaseOrderStatus;
import com.societix.treasury.domain.PurchaseRequestRevision;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Purchase orders, their lines and their submitted revisions (SOC-115 part 2). */
@Repository
public class PurchaseOrderRepository {

    private static final String COLUMNS = """
            purchase_order.id, purchase_order.tenant_id, purchase_order.number, purchase_order.vendor_id,
            vendor.display_name AS vendor_name, purchase_order.request_id, purchase_order.request_revision_id,
            purchase_order.quotation_id, purchase_order.order_date, purchase_order.expected_delivery,
            purchase_order.delivery_terms, purchase_order.payment_terms, purchase_order.amount_minor,
            purchase_order.gst_minor, purchase_order.total_minor, purchase_order.status, purchase_order.revision,
            purchase_order.issued_revision, purchase_order.created_by, purchase_order.created_at,
            purchase_order.cancelled_by, purchase_order.cancelled_at, purchase_order.cancel_reason,
            purchase_order.closed_by, purchase_order.closed_at, purchase_order.close_reason, purchase_order.version
            FROM purchase_order
            JOIN vendor ON vendor.tenant_id = purchase_order.tenant_id AND vendor.id = purchase_order.vendor_id
            """;
    private static final String REVISION_COLUMNS = """
            id, order_id, revision, amendment, terms::text AS terms, terms_digest, amount_minor, submitted_by,
            submitted_at, approval_round_id, policy_id, policy_version, outcome, decided_by, decided_at,
            decision_reason
            """;

    private final JdbcTemplate jdbc;

    public PurchaseOrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The next running number of the society, under a lock held to the end of the transaction. */
    public int nextNumber(UUID tenantId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                "purchase-order-number:" + tenantId);
        Integer last = jdbc.queryForObject("SELECT max(number) FROM purchase_order", Integer.class);
        return last == null ? 1 : last + 1;
    }

    public void insert(PurchaseOrder order) {
        jdbc.update("""
                INSERT INTO purchase_order (tenant_id, id, number, vendor_id, request_id, request_revision_id,
                    quotation_id, order_date, expected_delivery, delivery_terms, payment_terms, amount_minor, gst_minor,
                    created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, order.tenantId(), order.id(), order.number(), order.vendorId(), order.requestId(),
                order.requestRevisionId(), order.quotationId(), order.orderDate(), order.expectedDelivery(),
                order.deliveryTerms(), order.paymentTerms(), order.amountMinor(), order.gstMinor(), order.createdBy(),
                Timestamp.from(order.createdAt()));
        for (PurchaseOrder.Line line : order.lines()) {
            insertLine(order, line);
        }
    }

    /**
     * Replaces the header and lines of a draft. A current line id is updated in place, a new one is
     * inserted, and a current line left out is marked removed, never deleted.
     */
    public void replaceDraft(PurchaseOrder order, List<UUID> removedLineIds, Instant at) {
        jdbc.update("""
                UPDATE purchase_order SET order_date = ?, expected_delivery = ?, delivery_terms = ?, payment_terms = ?,
                    amount_minor = ?, gst_minor = ?
                WHERE id = ? AND status = 'DRAFT'
                """, order.orderDate(), order.expectedDelivery(), order.deliveryTerms(), order.paymentTerms(),
                order.amountMinor(), order.gstMinor(), order.id());
        for (UUID removed : removedLineIds) {
            jdbc.update("UPDATE purchase_order_line SET line_no = NULL, removed_at = ? "
                    + "WHERE order_id = ? AND id = ? AND removed_at IS NULL", Timestamp.from(at), order.id(), removed);
        }
        for (PurchaseOrder.Line line : order.lines()) {
            int updated = jdbc.update("""
                    UPDATE purchase_order_line SET line_no = ?, description = ?, hsn_sac = ?, qty = ?, uom = ?,
                        rate_minor = ?, discount_minor = ?, cgst_minor = ?, sgst_minor = ?, igst_minor = ?
                    WHERE order_id = ? AND id = ? AND removed_at IS NULL
                    """, line.lineNo(), line.description(), line.hsnSac(), line.qty(), line.uom(), line.rateMinor(),
                    line.discountMinor(), line.cgstMinor(), line.sgstMinor(), line.igstMinor(), order.id(), line.id());
            if (updated == 0) {
                insertLine(order, line);
            }
        }
    }

    private void insertLine(PurchaseOrder order, PurchaseOrder.Line line) {
        jdbc.update("""
                INSERT INTO purchase_order_line (tenant_id, id, order_id, line_no, request_line_id, description, hsn_sac,
                    qty, uom, rate_minor, discount_minor, cgst_minor, sgst_minor, igst_minor)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, order.tenantId(), line.id(), order.id(), line.lineNo(), line.requestLineId(), line.description(),
                line.hsnSac(), line.qty(), line.uom(), line.rateMinor(), line.discountMinor(), line.cgstMinor(),
                line.sgstMinor(), line.igstMinor());
    }

    public void updateStatus(UUID orderId, PurchaseOrderStatus from, PurchaseOrderStatus to) {
        int updated = jdbc.update("UPDATE purchase_order SET status = ? WHERE id = ? AND status = ?",
                to.name(), orderId, from.name());
        if (updated != 1) {
            throw new IllegalStateException("The purchase order was not " + from);
        }
    }

    /** The current revision was approved: the order is in force at {@code status}. */
    public void issue(UUID orderId, PurchaseOrderStatus status) {
        int updated = jdbc.update("UPDATE purchase_order SET status = ?, issued_revision = revision "
                + "WHERE id = ? AND status = 'SUBMITTED'", status.name(), orderId);
        if (updated != 1) {
            throw new IllegalStateException("The purchase order was not submitted");
        }
    }

    /** A rejection or an amendment: the order is a draft again, as the next revision. */
    public void returnToDraft(UUID orderId, PurchaseOrderStatus from) {
        int updated = jdbc.update("UPDATE purchase_order SET status = 'DRAFT', revision = revision + 1 "
                + "WHERE id = ? AND status = ?", orderId, from.name());
        if (updated != 1) {
            throw new IllegalStateException("The purchase order was not " + from);
        }
    }

    public void cancel(UUID orderId, UUID actorId, Instant at, String reason) {
        jdbc.update("UPDATE purchase_order SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = ?, "
                + "cancel_reason = ? WHERE id = ? AND status <> 'CANCELLED'",
                actorId, Timestamp.from(at), reason, orderId);
    }

    public void close(UUID orderId, UUID actorId, Instant at, String reason) {
        jdbc.update("UPDATE purchase_order SET status = 'CLOSED', closed_by = ?, closed_at = ?, close_reason = ? "
                + "WHERE id = ? AND status IN ('ISSUED', 'PART_RECEIVED', 'RECEIVED')",
                actorId, Timestamp.from(at), reason, orderId);
    }

    public Optional<PurchaseOrder> find(UUID id) {
        return one("SELECT " + COLUMNS + " WHERE purchase_order.id = ?", id).map(this::withLines);
    }

    public Optional<PurchaseOrder> findForUpdate(UUID id) {
        return one("SELECT " + COLUMNS + " WHERE purchase_order.id = ? FOR UPDATE OF purchase_order", id)
                .map(this::withLines);
    }

    /** Orders newest first, optionally in one status or of one request; lines are not loaded. */
    public List<PurchaseOrder> page(PurchaseOrderStatus status, UUID requestId, int offset, int limit) {
        String filter = status == null ? null : status.name();
        return jdbc.query("SELECT " + COLUMNS + " WHERE (?::text IS NULL OR purchase_order.status = ?::text) "
                + "AND (?::uuid IS NULL OR purchase_order.request_id = ?::uuid) "
                + "ORDER BY purchase_order.created_at DESC, purchase_order.id OFFSET ? LIMIT ?",
                (row, index) -> map(row), filter, filter, requestId, requestId, offset, limit);
    }

    /** Whether the purchase request has an order that is not cancelled. */
    public boolean liveForRequest(UUID requestId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM purchase_order WHERE request_id = ? AND status <> 'CANCELLED')",
                Boolean.class, requestId));
    }

    /** The terms last approved: what the order's vendor bills are checked against. */
    public record IssuedTerms(int revision, UUID vendorId, long totalMinor) {}

    /**
     * The vendor and total frozen in the order's issued revision; empty for an order never issued. While
     * an amendment is in draft or waiting for approval the header already holds the amended terms, so
     * nothing outside the amendment itself reads the header's amounts. Call it under the order's lock.
     */
    public Optional<IssuedTerms> issuedTerms(UUID orderId) {
        return jdbc.query("""
                SELECT revision.revision, (revision.terms->>'vendorId')::uuid AS vendor_id, revision.amount_minor
                FROM purchase_order_revision revision
                JOIN purchase_order ON purchase_order.tenant_id = revision.tenant_id
                    AND purchase_order.id = revision.order_id AND purchase_order.issued_revision = revision.revision
                WHERE revision.order_id = ? AND revision.outcome = 'APPROVED'
                """, (row, index) -> new IssuedTerms(row.getInt("revision"), row.getObject("vendor_id", UUID.class),
                row.getLong("amount_minor")), orderId).stream().findFirst();
    }

    /**
     * Gross plus input GST of the order's vendor bills that count against it: every one that is not
     * cancelled, a draft included.
     */
    public long billedMinor(UUID orderId) {
        Long billed = jdbc.queryForObject("SELECT COALESCE(sum(gross_minor + gst_input_minor), 0) FROM vendor_bill "
                + "WHERE po_id = ? AND status <> 'CANCELLED'", Long.class, orderId);
        return billed == null ? 0 : billed;
    }

    // ---- revisions -----------------------------------------------------------------------------------

    public void insertRevision(UUID tenantId, PurchaseOrderRevision revision) {
        jdbc.update("""
                INSERT INTO purchase_order_revision (tenant_id, id, order_id, revision, amendment, terms, terms_digest,
                    amount_minor, submitted_by, submitted_at, approval_round_id, policy_id, policy_version)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, revision.id(), revision.orderId(), revision.revision(), revision.amendment(),
                revision.termsJson(), revision.termsDigest(), revision.amountMinor(), revision.submittedBy(),
                Timestamp.from(revision.submittedAt()), revision.approvalRoundId(), revision.policyId(),
                revision.policyVersion());
    }

    public void decideRevision(UUID revisionId, PurchaseRequestRevision.Outcome outcome, UUID decidedBy, Instant at,
            String reason) {
        int updated = jdbc.update("UPDATE purchase_order_revision SET outcome = ?, decided_by = ?, decided_at = ?, "
                + "decision_reason = ? WHERE id = ? AND outcome = 'PENDING'",
                outcome.name(), decidedBy, Timestamp.from(at), reason, revisionId);
        if (updated != 1) {
            throw new IllegalStateException("The revision was already decided");
        }
    }

    public Optional<PurchaseOrderRevision> pendingRevision(UUID orderId) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_order_revision "
                        + "WHERE order_id = ? AND outcome = 'PENDING'", (row, index) -> mapRevision(row), orderId)
                .stream().findFirst();
    }

    public Optional<PurchaseOrderRevision> revision(UUID orderId, int revision) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_order_revision "
                        + "WHERE order_id = ? AND revision = ?", (row, index) -> mapRevision(row), orderId, revision)
                .stream().findFirst();
    }

    public List<PurchaseOrderRevision> revisions(UUID orderId) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_order_revision WHERE order_id = ? "
                + "ORDER BY revision", (row, index) -> mapRevision(row), orderId);
    }

    // ---- mapping -------------------------------------------------------------------------------------

    private Optional<PurchaseOrder> one(String sql, UUID id) {
        return jdbc.query(sql, (row, index) -> map(row), id).stream().findFirst();
    }

    private PurchaseOrder withLines(PurchaseOrder order) {
        return order.withLines(jdbc.query("""
                SELECT id, line_no, request_line_id, description, hsn_sac, qty, uom, rate_minor, discount_minor,
                    taxable_minor, cgst_minor, sgst_minor, igst_minor, line_total_minor,
                    purchase_order_line_received(tenant_id, id) AS received_qty
                FROM purchase_order_line WHERE order_id = ? AND removed_at IS NULL ORDER BY line_no
                """, (row, index) -> new PurchaseOrder.Line(
                row.getObject("id", UUID.class),
                row.getInt("line_no"),
                row.getObject("request_line_id", UUID.class),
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
                row.getLong("line_total_minor"),
                row.getBigDecimal("received_qty").setScale(3)), order.id()));
    }

    private static PurchaseOrder map(ResultSet row) throws SQLException {
        return new PurchaseOrder(
                row.getObject("id", UUID.class),
                row.getObject("tenant_id", UUID.class),
                row.getInt("number"),
                row.getObject("vendor_id", UUID.class),
                row.getString("vendor_name"),
                row.getObject("request_id", UUID.class),
                row.getObject("request_revision_id", UUID.class),
                row.getObject("quotation_id", UUID.class),
                row.getObject("order_date", LocalDate.class),
                row.getObject("expected_delivery", LocalDate.class),
                row.getString("delivery_terms"),
                row.getString("payment_terms"),
                row.getLong("amount_minor"),
                row.getLong("gst_minor"),
                row.getLong("total_minor"),
                PurchaseOrderStatus.valueOf(row.getString("status")),
                row.getInt("revision"),
                row.getObject("issued_revision", Integer.class),
                row.getObject("created_by", UUID.class),
                instant(row, "created_at"),
                row.getObject("cancelled_by", UUID.class),
                instant(row, "cancelled_at"),
                row.getString("cancel_reason"),
                row.getObject("closed_by", UUID.class),
                instant(row, "closed_at"),
                row.getString("close_reason"),
                row.getLong("version"),
                List.of());
    }

    private static PurchaseOrderRevision mapRevision(ResultSet row) throws SQLException {
        return new PurchaseOrderRevision(
                row.getObject("id", UUID.class),
                row.getObject("order_id", UUID.class),
                row.getInt("revision"),
                row.getBoolean("amendment"),
                row.getString("terms"),
                row.getString("terms_digest"),
                row.getLong("amount_minor"),
                row.getObject("submitted_by", UUID.class),
                instant(row, "submitted_at"),
                row.getObject("approval_round_id", UUID.class),
                row.getObject("policy_id", UUID.class),
                row.getInt("policy_version"),
                PurchaseRequestRevision.Outcome.valueOf(row.getString("outcome")),
                row.getObject("decided_by", UUID.class),
                instant(row, "decided_at"),
                row.getString("decision_reason"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
