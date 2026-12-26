package com.societix.treasury.data;

import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.VendorPayout;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PayoutLedgerRepository {

    private static final String[] ACCOUNT_CODES = {"1000", "1300", "2000", "2100", "5000"};

    private final JdbcTemplate jdbcTemplate;

    public PayoutLedgerRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Fails before money moves if the payout journal could not be booked later.
     *
     * <p>Called on submission, so a payout is never handed to the payment aggregator when the
     * payout account is missing.
     */
    public void requireAccountsAvailable() {
        accounts();
    }

    public UUID post(VendorPayout payout, PostingPeriod period, String postedBy) {
        Map<String, Long> accounts = accounts();

        UUID transactionId = UUID.randomUUID();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_transaction(
                        id, tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, period_id, posted_by)
                    VALUES (?, ?, ?, ?, 'VENDOR_PAYOUT', ?, ?, ?, ?)
                    """,
                    transactionId,
                    payout.tenantId(),
                    period.postingDate(),
                    "Vendor payout " + payout.id(),
                    payout.id().toString(),
                    "vendor-payout:" + payout.id(),
                    period.periodId(),
                    postedBy);
        } catch (DataAccessException exception) {
            if (isPostingPeriodRejection(exception)) {
                throw new com.societix.treasury.domain.PayoutPeriodClosedException("No open accounting period contains the payout date");
            }
            throw exception;
        }
        // SOC-113: a payout against bills settles what the bills booked as payable.
        List<Map.Entry<Long, Long>> settled = jdbcTemplate.query(
                """
                SELECT bill.payable_account_id, SUM(allocation.amount_minor)
                FROM payout_allocation allocation
                JOIN vendor_bill bill ON bill.tenant_id = allocation.tenant_id AND bill.id = allocation.bill_id
                WHERE allocation.payout_id = ? GROUP BY bill.payable_account_id ORDER BY bill.payable_account_id
                """,
                (result, row) -> Map.entry(result.getLong(1), result.getLong(2)),
                payout.id());
        if (!settled.isEmpty()) {
            for (Map.Entry<Long, Long> payable : settled) {
                debit(transactionId, payout.tenantId(), payable.getKey(), payable.getValue());
            }
            credit(transactionId, payout.tenantId(), accounts.get("1000"), payout.netAmountMinor());
            return transactionId;
        }
        debit(transactionId, payout.tenantId(), accounts.get("5000"), payout.baseAmountMinor());
        if (payout.gstInputTaxMinor() > 0) {
            debit(transactionId, payout.tenantId(), accounts.get("1300"), payout.gstInputTaxMinor());
        }
        if (payout.tdsWithheldMinor() > 0) {
            credit(transactionId, payout.tenantId(), accounts.get("2100"), payout.tdsWithheldMinor());
        }
        credit(transactionId, payout.tenantId(), accounts.get("1000"), payout.netAmountMinor());
        return transactionId;
    }

    /**
     * Posts the reversal of a payout's journal: the same lines with debits and credits swapped, linked
     * to the original by {@code reverses_txn}. Used when an executed payout fails or comes back.
     */
    public UUID reverse(VendorPayout payout, PostingPeriod period, String postedBy, String reason) {
        UUID transactionId = UUID.randomUUID();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_transaction(
                        id, tenant_id, txn_date, description, source_type, source_ref,
                        idempotency_key, reverses_txn, period_id, posted_by)
                    VALUES (?, ?, ?, ?, 'VENDOR_PAYOUT_REVERSAL', ?, ?, ?, ?, ?)
                    """,
                    transactionId,
                    payout.tenantId(),
                    period.postingDate(),
                    "Reversal of vendor payout " + payout.id() + ": " + reason,
                    payout.id().toString(),
                    "vendor-payout-reversal:" + payout.id(),
                    payout.ledgerTransactionId(),
                    period.periodId(),
                    postedBy);
        } catch (DataAccessException exception) {
            if (isPostingPeriodRejection(exception)) {
                throw new com.societix.treasury.domain.PayoutPeriodClosedException("No open accounting period accepts the reversal");
            }
            throw exception;
        }
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor, memo)
                SELECT tenant_id, ?, account_id, credit_minor, debit_minor, memo
                FROM ledger_entry WHERE txn_id = ? ORDER BY id
                """,
                transactionId,
                payout.ledgerTransactionId());
        return transactionId;
    }

    /** True when the database refused the journal because no open period accepts its date. */
    public static boolean isPostingPeriodRejection(DataAccessException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof SQLException sqlException) {
                String message = sqlException.getMessage();
                if (("23503".equals(sqlException.getSQLState())
                                && message.contains("the accounting period does not exist"))
                        || ("23514".equals(sqlException.getSQLState())
                                && (message.contains("the accounting period does not contain the posting date")
                                        || (message.contains("the accounting period is ")
                                                && message.contains("and does not accept this posting"))))) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    private Map<String, Long> accounts() {
        Map<String, Long> accounts = jdbcTemplate.query(
                        "SELECT code, id FROM ledger_account WHERE code = ANY (?) AND active",
                        prepared -> prepared.setArray(
                                1, prepared.getConnection().createArrayOf("text", ACCOUNT_CODES)),
                        (result, rowNumber) -> Map.entry(result.getString(1), result.getLong(2)))
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        for (String accountCode : ACCOUNT_CODES) {
            if (!accounts.containsKey(accountCode)) {
                throw new PayoutConflictException("A required payout ledger account is unavailable");
            }
        }
        return accounts;
    }

    private void debit(UUID transactionId, UUID tenantId, long accountId, long amount) {
        entry(transactionId, tenantId, accountId, amount, 0);
    }

    private void credit(UUID transactionId, UUID tenantId, long accountId, long amount) {
        entry(transactionId, tenantId, accountId, 0, amount);
    }

    private void entry(UUID transactionId, UUID tenantId, long accountId, long debit, long credit) {
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor)
                VALUES (?, ?, ?, ?, ?)
                """,
                tenantId,
                transactionId,
                accountId,
                debit,
                credit);
    }
}
