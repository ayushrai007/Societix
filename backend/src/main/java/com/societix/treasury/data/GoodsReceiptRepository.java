package com.societix.treasury.data;

import com.societix.treasury.domain.GoodsReceipt;
import com.societix.treasury.domain.GoodsReceiptStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Goods receipts against purchase orders and their lines (SOC-115 part 2). */
@Repository
public class GoodsReceiptRepository {

    private static final String COLUMNS = """
            id, tenant_id, number, order_id, received_on, note, status, excess_minor, approval_round_id, policy_id,
            policy_version, terms_digest, decided_by, decided_at, decision_reason, recorded_by, created_at,
            reversed_by, reversed_at, reverse_reason, version
            """;

    private final JdbcTemplate jdbc;

    public GoodsReceiptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The next running number of the society, under a lock held to the end of the transaction. */
    public int nextNumber(UUID tenantId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                "goods-receipt-number:" + tenantId);
        Integer last = jdbc.queryForObject("SELECT max(number) FROM goods_receipt", Integer.class);
        return last == null ? 1 : last + 1;
    }

    /** Inserts the receipt and its lines; the database sets each line's remaining quantity. */
    public void insert(GoodsReceipt receipt) {
        jdbc.update("""
                INSERT INTO goods_receipt (tenant_id, id, number, order_id, received_on, note, status, excess_minor,
                    approval_round_id, policy_id, policy_version, terms_digest, recorded_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, receipt.tenantId(), receipt.id(), receipt.number(), receipt.orderId(), receipt.receivedOn(),
                receipt.note(), receipt.status().name(), receipt.excessMinor(), receipt.approvalRoundId(),
                receipt.policyId(), receipt.policyVersion(), receipt.termsDigest(), receipt.recordedBy());
        for (GoodsReceipt.Line line : receipt.lines()) {
            jdbc.update("""
                    INSERT INTO goods_receipt_line (tenant_id, receipt_id, line_no, order_line_id, qty, remaining_before)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, receipt.tenantId(), receipt.id(), line.lineNo(), line.orderLineId(), line.qty(),
                    line.remainingBefore());
        }
    }

    public void approve(UUID receiptId, UUID deciderId, Instant at) {
        decide(receiptId, GoodsReceiptStatus.RECORDED, deciderId, at, null);
    }

    public void reject(UUID receiptId, UUID deciderId, Instant at, String reason) {
        decide(receiptId, GoodsReceiptStatus.REJECTED, deciderId, at, reason);
    }

    private void decide(UUID receiptId, GoodsReceiptStatus status, UUID deciderId, Instant at, String reason) {
        int updated = jdbc.update("UPDATE goods_receipt SET status = ?, decided_by = ?, decided_at = ?, "
                + "decision_reason = ? WHERE id = ? AND status = 'PENDING_APPROVAL'",
                status.name(), deciderId, Timestamp.from(at), reason, receiptId);
        if (updated != 1) {
            throw new IllegalStateException("The goods receipt was not waiting for approval");
        }
    }

    public void reverse(UUID receiptId, UUID actorId, Instant at, String reason) {
        int updated = jdbc.update("UPDATE goods_receipt SET status = 'REVERSED', reversed_by = ?, reversed_at = ?, "
                + "reverse_reason = ? WHERE id = ? AND status = 'RECORDED'",
                actorId, Timestamp.from(at), reason, receiptId);
        if (updated != 1) {
            throw new IllegalStateException("The goods receipt was not recorded");
        }
    }

    public Optional<GoodsReceipt> find(UUID receiptId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " FROM goods_receipt WHERE id = ?",
                (row, index) -> map(row), receiptId)).stream().findFirst();
    }

    public Optional<GoodsReceipt> findForUpdate(UUID receiptId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " FROM goods_receipt WHERE id = ? FOR UPDATE",
                (row, index) -> map(row), receiptId)).stream().findFirst();
    }

    /** Every receipt of the order, oldest first, with its lines. */
    public List<GoodsReceipt> forOrder(UUID orderId) {
        return withLines(jdbc.query("SELECT " + COLUMNS + " FROM goods_receipt WHERE order_id = ? "
                + "ORDER BY created_at, number", (row, index) -> map(row), orderId));
    }

    public boolean pendingForOrder(UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM goods_receipt "
                + "WHERE order_id = ? AND status = 'PENDING_APPROVAL')", Boolean.class, orderId));
    }

    private List<GoodsReceipt> withLines(List<GoodsReceipt> receipts) {
        if (receipts.isEmpty()) {
            return receipts;
        }
        Map<UUID, List<GoodsReceipt.Line>> lines = new LinkedHashMap<>();
        receipts.forEach(receipt -> lines.put(receipt.id(), new ArrayList<>()));
        jdbc.query("""
                SELECT receipt_id, line_no, order_line_id, qty, remaining_before, excess_qty
                FROM goods_receipt_line
                WHERE receipt_id IN (SELECT id FROM goods_receipt WHERE order_id = ?)
                ORDER BY receipt_id, line_no
                """, row -> {
                    List<GoodsReceipt.Line> found = lines.get(row.getObject("receipt_id", UUID.class));
                    if (found != null) {
                        found.add(new GoodsReceipt.Line(row.getInt("line_no"), row.getObject("order_line_id", UUID.class),
                                row.getBigDecimal("qty"), row.getBigDecimal("remaining_before"),
                                row.getBigDecimal("excess_qty")));
                    }
                }, receipts.getFirst().orderId());
        return receipts.stream().map(receipt -> receipt.withLines(lines.get(receipt.id()))).toList();
    }

    private static GoodsReceipt map(ResultSet row) throws SQLException {
        return new GoodsReceipt(
                row.getObject("id", UUID.class),
                row.getObject("tenant_id", UUID.class),
                row.getInt("number"),
                row.getObject("order_id", UUID.class),
                row.getObject("received_on", LocalDate.class),
                row.getString("note"),
                GoodsReceiptStatus.valueOf(row.getString("status")),
                row.getLong("excess_minor"),
                row.getObject("approval_round_id", UUID.class),
                row.getObject("policy_id", UUID.class),
                row.getObject("policy_version", Integer.class),
                row.getString("terms_digest"),
                row.getObject("decided_by", UUID.class),
                instant(row, "decided_at"),
                row.getString("decision_reason"),
                row.getObject("recorded_by", UUID.class),
                instant(row, "created_at"),
                row.getObject("reversed_by", UUID.class),
                instant(row, "reversed_at"),
                row.getString("reverse_reason"),
                row.getLong("version"),
                List.of());
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
