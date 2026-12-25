package com.societix.treasury.data;

import com.societix.treasury.domain.VendorBill;
import com.societix.treasury.domain.VendorBillStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Vendor bills and the payout allocations that settle them (SOC-113). */
@Repository
public class VendorBillRepository {

    private static final String COLUMNS = """
            id, tenant_id, vendor_id, vendor_invoice_no, bill_date, due_on, po_id, gross_minor, gst_input_minor,
            tds_section, tds_minor, payable_minor, expense_account_id, payable_account_id, status, description,
            maker_id, checker_id, approved_at, txn_id, cancelled_by, cancelled_at, cancel_reason, reversal_txn_id,
            idempotency_key, created_at, version
            """;

    /** Executed payouts have paid; requested, approved and submitted ones are on their way. */
    private static final String PAID = """
            COALESCE((SELECT SUM(allocation.amount_minor) FROM payout_allocation allocation
                      JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id
                                               AND payout.id = allocation.payout_id
                      WHERE allocation.tenant_id = bill.tenant_id AND allocation.bill_id = bill.id
                        AND payout.status = 'EXECUTED'), 0)
            """;
    private static final String IN_PAYMENT = """
            COALESCE((SELECT SUM(allocation.amount_minor) FROM payout_allocation allocation
                      JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id
                                               AND payout.id = allocation.payout_id
                      WHERE allocation.tenant_id = bill.tenant_id AND allocation.bill_id = bill.id
                        AND payout.status IN ('REQUESTED', 'APPROVED', 'SUBMITTED')), 0)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<VendorBill> rowMapper = this::map;

    public VendorBillRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** False when the idempotency key is already used; a duplicate invoice number throws. */
    public boolean insert(VendorBill bill) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO vendor_bill(
                            id, tenant_id, vendor_id, vendor_invoice_no, bill_date, due_on, po_id, gross_minor,
                            gst_input_minor, tds_section, tds_minor, expense_account_id, payable_account_id,
                            description, maker_id, idempotency_key, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        bill.id(),
                        bill.tenantId(),
                        bill.vendorId(),
                        bill.vendorInvoiceNo(),
                        bill.billDate(),
                        bill.dueOn(),
                        bill.poId(),
                        bill.grossMinor(),
                        bill.gstInputMinor(),
                        bill.tdsSection(),
                        bill.tdsMinor(),
                        bill.expenseAccountId(),
                        bill.payableAccountId(),
                        bill.description(),
                        bill.makerId(),
                        bill.idempotencyKey(),
                        Timestamp.from(bill.createdAt()))
                == 1;
    }

    public Optional<VendorBill> find(UUID id) {
        return one("SELECT " + COLUMNS + " FROM vendor_bill WHERE id = ?", id);
    }

    public Optional<VendorBill> findForUpdate(UUID id) {
        return one("SELECT " + COLUMNS + " FROM vendor_bill WHERE id = ? FOR UPDATE", id);
    }

    public Optional<VendorBill> findByIdempotencyKey(String key) {
        return one("SELECT " + COLUMNS + " FROM vendor_bill WHERE idempotency_key = ?", key);
    }

    /** Bills newest first, optionally for one vendor or in one status. */
    public List<VendorBill> page(UUID vendorId, VendorBillStatus status, int offset, int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM vendor_bill WHERE (?::uuid IS NULL OR vendor_id = ?::uuid) "
                        + "AND (?::text IS NULL OR status = ?::text) ORDER BY bill_date DESC, created_at DESC, id "
                        + "OFFSET ? LIMIT ?",
                rowMapper,
                vendorId,
                vendorId,
                status == null ? null : status.name(),
                status == null ? null : status.name(),
                offset,
                limit);
    }

    public void saveApproval(VendorBill bill) {
        jdbcTemplate.update(
                "UPDATE vendor_bill SET status = 'APPROVED', checker_id = ?, approved_at = ?, txn_id = ? "
                        + "WHERE id = ? AND status = 'DRAFT'",
                bill.checkerId(),
                Timestamp.from(bill.approvedAt()),
                bill.transactionId(),
                bill.id());
    }

    public void saveCancellation(VendorBill bill) {
        jdbcTemplate.update(
                "UPDATE vendor_bill SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = ?, cancel_reason = ?, "
                        + "reversal_txn_id = ? WHERE id = ? AND status IN ('DRAFT', 'APPROVED')",
                bill.cancelledBy(),
                Timestamp.from(bill.cancelledAt()),
                bill.cancelReason(),
                bill.reversalTransactionId(),
                bill.id());
    }

    /** True when a payout that is not closed is allocated to the bill. */
    public boolean hasLivePayout(UUID billId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM payout_allocation allocation
                               JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id
                                                        AND payout.id = allocation.payout_id
                               WHERE allocation.bill_id = ?
                                 AND payout.status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED'))
                """,
                Boolean.class,
                billId));
    }

    // Allocations ------------------------------------------------------------------------------------

    public record Allocation(UUID billId, long amountMinor) {}

    public void insertAllocation(UUID tenantId, UUID payoutId, Allocation allocation) {
        jdbcTemplate.update(
                "INSERT INTO payout_allocation(tenant_id, payout_id, bill_id, amount_minor) VALUES (?, ?, ?, ?)",
                tenantId,
                payoutId,
                allocation.billId(),
                allocation.amountMinor());
    }

    public List<Allocation> allocations(UUID payoutId) {
        return jdbcTemplate.query(
                "SELECT bill_id, amount_minor FROM payout_allocation WHERE payout_id = ? ORDER BY bill_id",
                (result, row) -> new Allocation(result.getObject(1, UUID.class), result.getLong(2)),
                payoutId);
    }

    /** A payout against a bill, as the bill's detail shows it. */
    public record BillPayment(UUID payoutId, long amountMinor, String payoutStatus, LocalDate payoutDate) {}

    public List<BillPayment> payments(UUID billId) {
        return jdbcTemplate.query(
                """
                SELECT allocation.payout_id, allocation.amount_minor, payout.status, payout.payout_date
                FROM payout_allocation allocation
                JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id AND payout.id = allocation.payout_id
                WHERE allocation.bill_id = ? ORDER BY payout.requested_at, payout.id
                """,
                (result, row) -> new BillPayment(
                        result.getObject(1, UUID.class),
                        result.getLong(2),
                        result.getString(3),
                        result.getObject(4, LocalDate.class)),
                billId);
    }

    // Outstanding and ageing -------------------------------------------------------------------------

    /** An approved bill that is not fully paid: what is paid, what is on its way, and what is left. */
    public record OpenBill(VendorBill bill, long paidMinor, long inPaymentMinor) {
        public long outstandingMinor() {
            return bill.payableMinor() - paidMinor;
        }
    }

    public List<OpenBill> openBills(UUID vendorId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + ", " + PAID + " AS paid_minor, " + IN_PAYMENT + " AS in_payment_minor "
                        + "FROM vendor_bill bill WHERE (?::uuid IS NULL OR vendor_id = ?::uuid) "
                        + "AND status IN ('APPROVED', 'PART_PAID') ORDER BY due_on, bill_date, id",
                (result, row) -> new OpenBill(map(result, row), result.getLong("paid_minor"),
                        result.getLong("in_payment_minor")),
                vendorId,
                vendorId);
    }

    /**
     * Bills approved on or before {@code asOf}, less what was paid by then. A payout counts as paid when
     * it executed on or before {@code asOf} and has not failed or come back.
     */
    public List<OpenBill> openBillsAsOf(LocalDate asOf) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + ", "
                        + """
                        COALESCE((SELECT SUM(allocation.amount_minor) FROM payout_allocation allocation
                                  JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id
                                                           AND payout.id = allocation.payout_id
                                  WHERE allocation.tenant_id = bill.tenant_id AND allocation.bill_id = bill.id
                                    AND payout.status = 'EXECUTED' AND payout.payout_date <= ?), 0) AS paid_minor
                        """
                        + ", 0 AS in_payment_minor FROM vendor_bill bill "
                        + "WHERE status IN ('APPROVED', 'PART_PAID', 'PAID') AND bill_date <= ? "
                        + "ORDER BY vendor_id, due_on, id",
                (result, row) -> new OpenBill(map(result, row), result.getLong("paid_minor"), 0),
                asOf,
                asOf);
    }

    private Optional<VendorBill> one(String sql, Object argument) {
        return jdbcTemplate.query(sql, rowMapper, argument).stream().findFirst();
    }

    private VendorBill map(ResultSet result, int rowNumber) throws SQLException {
        return new VendorBill(
                result.getObject("id", UUID.class),
                result.getObject("tenant_id", UUID.class),
                result.getObject("vendor_id", UUID.class),
                result.getString("vendor_invoice_no"),
                result.getObject("bill_date", LocalDate.class),
                result.getObject("due_on", LocalDate.class),
                result.getObject("po_id", UUID.class),
                result.getLong("gross_minor"),
                result.getLong("gst_input_minor"),
                result.getString("tds_section"),
                result.getLong("tds_minor"),
                result.getLong("payable_minor"),
                result.getLong("expense_account_id"),
                result.getLong("payable_account_id"),
                VendorBillStatus.valueOf(result.getString("status")),
                result.getString("description"),
                result.getObject("maker_id", UUID.class),
                result.getObject("checker_id", UUID.class),
                instant(result.getTimestamp("approved_at")),
                result.getObject("txn_id", UUID.class),
                result.getObject("cancelled_by", UUID.class),
                instant(result.getTimestamp("cancelled_at")),
                result.getString("cancel_reason"),
                result.getObject("reversal_txn_id", UUID.class),
                result.getString("idempotency_key"),
                instant(result.getTimestamp("created_at")),
                result.getLong("version"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
