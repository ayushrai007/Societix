package com.societix.treasury.data;

import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.VendorPayout;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PayoutLedgerRepository {

    private static final String[] ACCOUNT_CODES = {"1000", "1300", "2100", "5000"};

    private final JdbcTemplate jdbcTemplate;

    public PayoutLedgerRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Fails before money moves if the payout journal could not be booked later.
     *
     * <p>Called on submission, so a payout is never handed to the payment aggregator when the
     * accounting period is closed or a payout account is missing.
     */
    public void requirePostable(VendorPayout payout) {
        openPeriod(payout);
        accounts();
    }

    public UUID post(VendorPayout payout, String postedBy) {
        long periodId = openPeriod(payout);
        Map<String, Long> accounts = accounts();

        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_transaction(
                    id, tenant_id, txn_date, description, source_type, source_ref,
                    idempotency_key, period_id, posted_by)
                VALUES (?, ?, ?, ?, 'VENDOR_PAYOUT', ?, ?, ?, ?)
                """,
                transactionId,
                payout.tenantId(),
                payout.payoutDate(),
                "Vendor payout " + payout.id(),
                payout.id().toString(),
                "vendor-payout:" + payout.id(),
                periodId,
                postedBy);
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

    private long openPeriod(VendorPayout payout) {
        return jdbcTemplate.query(
                        """
                        SELECT id FROM accounting_period
                        WHERE ? BETWEEN starts_on AND ends_on AND status = 'OPEN'
                        ORDER BY starts_on DESC LIMIT 1
                        """,
                        (result, rowNumber) -> result.getLong(1),
                        payout.payoutDate())
                .stream()
                .findFirst()
                .orElseThrow(() -> new PayoutConflictException(
                        "No open accounting period contains the payout date"));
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
