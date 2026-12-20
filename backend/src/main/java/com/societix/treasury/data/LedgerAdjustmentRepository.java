package com.societix.treasury.data;

import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.LedgerAdjustment;
import com.societix.treasury.domain.PostingPeriod;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Manual adjustment journals. Row-level security scopes every query. */
@Repository
public class LedgerAdjustmentRepository {

    private static final String SOURCE_TYPE = "ADJUSTMENT";
    /** Keeps a caller's key apart from the keys that other posting paths derive, such as payouts. */
    private static final String KEY_PREFIX = "adjustment:";

    private final JdbcTemplate jdbc;

    public LedgerAdjustmentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Ids of the active accounts among {@code codes}, by code. */
    public Map<String, Long> findActiveAccounts(Collection<String> codes) {
        Map<String, Long> accounts = new HashMap<>();
        jdbc.query(
                "SELECT code, id FROM ledger_account WHERE code = ANY (?) AND active",
                prepared -> prepared.setArray(
                        1, prepared.getConnection().createArrayOf("text", codes.toArray())),
                result -> {
                    accounts.put(result.getString("code"), result.getLong("id"));
                });
        return accounts;
    }

    /** False if the idempotency key is already used in this society; nothing is posted then. */
    public boolean insert(
            UUID tenantId,
            PostingPeriod period,
            String reason,
            UUID postedBy,
            String idempotencyKey,
            List<JournalLine> lines,
            Map<String, Long> accounts) {
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update(
                """
                INSERT INTO ledger_transaction(id, tenant_id, txn_date, description, source_type, source_ref,
                    idempotency_key, period_id, posted_by, entry_kind, adjustment_reason)
                VALUES (?, ?, ?, 'Adjustment', ?, ?, ?, ?, ?, 'ADJUSTMENT', ?)
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                """,
                id,
                tenantId,
                period.postingDate(),
                SOURCE_TYPE,
                id.toString(),
                KEY_PREFIX + idempotencyKey,
                period.periodId(),
                postedBy.toString(),
                reason);
        if (inserted == 0) {
            return false;
        }
        for (JournalLine line : lines) {
            jdbc.update(
                    "INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor, memo) "
                            + "VALUES (?, ?, ?, ?, ?, ?)",
                    tenantId,
                    id,
                    accounts.get(line.accountCode()),
                    line.debitMinor(),
                    line.creditMinor(),
                    line.memo());
        }
        return true;
    }

    /** A manual adjustment of the transaction's society; another kind of journal is not one. */
    public Optional<LedgerAdjustment> findById(UUID id) {
        return find("id = ? AND entry_kind = 'ADJUSTMENT'", id);
    }

    public Optional<LedgerAdjustment> findByIdempotencyKey(String idempotencyKey) {
        return find("idempotency_key = ?", KEY_PREFIX + idempotencyKey);
    }

    private Optional<LedgerAdjustment> find(String predicate, Object argument) {
        return jdbc.query(
                        """
                        SELECT id, txn_date, period_id, adjustment_reason, posted_by, posted_at
                        FROM ledger_transaction WHERE\s""" + predicate,
                        (result, rowNumber) -> {
                            UUID id = result.getObject("id", UUID.class);
                            return new LedgerAdjustment(
                                    id,
                                    result.getObject("txn_date", LocalDate.class),
                                    result.getLong("period_id"),
                                    result.getString("adjustment_reason"),
                                    UUID.fromString(result.getString("posted_by")),
                                    AccountingPeriodRepository.instant(result, "posted_at"),
                                    findLines(id));
                        },
                        argument)
                .stream()
                .findFirst();
    }

    private List<JournalLine> findLines(UUID journalId) {
        return jdbc.query(
                """
                SELECT account.code, entry.debit_minor, entry.credit_minor, entry.memo
                FROM ledger_entry entry
                JOIN ledger_account account ON account.tenant_id = entry.tenant_id AND account.id = entry.account_id
                WHERE entry.txn_id = ? ORDER BY entry.id
                """,
                (result, rowNumber) -> new JournalLine(
                        result.getString("code"),
                        result.getLong("debit_minor"),
                        result.getLong("credit_minor"),
                        result.getString("memo")),
                journalId);
    }
}
