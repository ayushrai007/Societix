package com.societix.treasury.data;

import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.VendorBill;
import com.societix.treasury.domain.VendorBillException;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The accrual journal of an approved vendor bill (SOC-113): expense and input GST on the debit side,
 * TDS payable and the vendor's payable on the credit side.
 */
@Repository
public class VendorBillLedgerRepository {

    private final JdbcTemplate jdbcTemplate;

    public VendorBillLedgerRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** The account by code, or empty when the society has none that is active. */
    public java.util.Optional<Long> activeAccount(String code) {
        return jdbcTemplate.queryForList("SELECT id FROM ledger_account WHERE code = ? AND active", Long.class, code)
                .stream()
                .findFirst();
    }

    /** True when the account exists in this society, is active and has the type. */
    public boolean isActive(long accountId, String type) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ledger_account WHERE id = ? AND type = ? AND active)",
                Boolean.class,
                accountId,
                type));
    }

    public UUID accrue(VendorBill bill, PostingPeriod period, String postedBy) {
        long gstAccount = activeAccount("1300").orElseThrow(VendorBillLedgerRepository::accountsMissing);
        long tdsAccount = activeAccount("2100").orElseThrow(VendorBillLedgerRepository::accountsMissing);
        UUID transactionId = UUID.randomUUID();
        transaction(transactionId, bill, period, postedBy, "VENDOR_BILL", "vendor-bill:" + bill.id(), null,
                "Vendor bill " + bill.vendorInvoiceNo());
        entry(transactionId, bill.tenantId(), bill.expenseAccountId(), bill.grossMinor(), 0);
        if (bill.gstInputMinor() > 0) {
            entry(transactionId, bill.tenantId(), gstAccount, bill.gstInputMinor(), 0);
        }
        if (bill.tdsMinor() > 0) {
            entry(transactionId, bill.tenantId(), tdsAccount, 0, bill.tdsMinor());
        }
        entry(transactionId, bill.tenantId(), bill.payableAccountId(), 0, bill.payableMinor());
        return transactionId;
    }

    /** The accrual with debits and credits swapped, for a cancelled approved bill. */
    public UUID reverse(VendorBill bill, PostingPeriod period, String postedBy, String reason) {
        UUID transactionId = UUID.randomUUID();
        transaction(transactionId, bill, period, postedBy, "VENDOR_BILL_REVERSAL", "vendor-bill-reversal:" + bill.id(),
                bill.transactionId(), "Cancellation of vendor bill " + bill.vendorInvoiceNo() + ": " + reason);
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor, memo)
                SELECT tenant_id, ?, account_id, credit_minor, debit_minor, memo
                FROM ledger_entry WHERE txn_id = ? ORDER BY id
                """,
                transactionId,
                bill.transactionId());
        return transactionId;
    }

    private void transaction(
            UUID transactionId,
            VendorBill bill,
            PostingPeriod period,
            String postedBy,
            String sourceType,
            String idempotencyKey,
            UUID reverses,
            String description) {
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_transaction(
                        id, tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, reverses_txn, period_id, posted_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    transactionId,
                    bill.tenantId(),
                    period.postingDate(),
                    description.length() > 500 ? description.substring(0, 500) : description,
                    sourceType,
                    bill.id().toString(),
                    idempotencyKey,
                    reverses,
                    period.periodId(),
                    postedBy);
        } catch (DataAccessException exception) {
            if (PayoutLedgerRepository.isPostingPeriodRejection(exception)) {
                throw VendorBillException.periodClosed("No open accounting period accepts this journal's date");
            }
            throw exception;
        }
    }

    private void entry(UUID transactionId, UUID tenantId, long accountId, long debit, long credit) {
        jdbcTemplate.update(
                "INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor) VALUES (?, ?, ?, ?, ?)",
                tenantId,
                transactionId,
                accountId,
                debit,
                credit);
    }

    private static VendorBillException accountsMissing() {
        return VendorBillException.invalidTransition("A required ledger account for vendor bills is unavailable");
    }
}
