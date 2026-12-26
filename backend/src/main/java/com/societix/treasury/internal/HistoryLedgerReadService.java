package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.posting.HistoryLedgerReads;
import java.sql.Array;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Ledger and period reads for verifying a history import (SOC-202). Row-level security scopes each query. */
@Service
public class HistoryLedgerReadService implements HistoryLedgerReads {

    private final TenantSql tenantSql;
    private final JdbcTemplate jdbc;

    public HistoryLedgerReadService(TenantSql tenantSql, JdbcTemplate jdbc) {
        this.tenantSql = tenantSql;
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<LocalDate> postedDate(UUID tenantId, String sourceType, String sourceKey) {
        tenantSql.setTenant(tenantId);
        return jdbc.query(
                        "SELECT txn_date FROM ledger_transaction WHERE idempotency_key = ?",
                        (row, number) -> row.getObject("txn_date", LocalDate.class),
                        "import:" + sourceType + ":" + sourceKey)
                .stream()
                .findFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Set<String> accountCodes(UUID tenantId, Collection<String> codes) {
        tenantSql.setTenant(tenantId);
        if (codes.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(jdbc.query(
                "SELECT code FROM ledger_account WHERE code = ANY(?)",
                (row, number) -> row.getString("code"),
                textArray(codes)));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<PeriodEnd> periodsEndingBetween(UUID tenantId, LocalDate from, LocalDate to) {
        tenantSql.setTenant(tenantId);
        return jdbc.query(
                "SELECT id, starts_on, ends_on, status FROM accounting_period WHERE ends_on BETWEEN ? AND ? "
                        + "ORDER BY ends_on, id",
                (row, number) -> new PeriodEnd(
                        row.getLong("id"),
                        row.getObject("starts_on", LocalDate.class),
                        row.getObject("ends_on", LocalDate.class),
                        row.getString("status")),
                from,
                to);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Set<String> accountsPostedBy(UUID tenantId, ImportedSource source) {
        tenantSql.setTenant(tenantId);
        return new HashSet<>(jdbc.query(
                """
                SELECT DISTINCT account.code
                FROM ledger_transaction txn
                JOIN ledger_entry entry ON entry.tenant_id = txn.tenant_id AND entry.txn_id = txn.id
                JOIN ledger_account account ON account.tenant_id = entry.tenant_id AND account.id = entry.account_id
                WHERE txn.source_type = ? AND txn.source_ref = ANY(?)
                """,
                (row, number) -> row.getString("code"),
                source.sourceType(),
                textArray(refs(source))));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<DailyTotal> dailyTotals(
            UUID tenantId, Collection<String> accountCodes, LocalDate through, ImportedSource source) {
        tenantSql.setTenant(tenantId);
        if (accountCodes.isEmpty()) {
            return List.of();
        }
        return jdbc.query(
                """
                SELECT account.code, txn.txn_date,
                       sum(entry.debit_minor) AS debit, sum(entry.credit_minor) AS credit,
                       coalesce(sum(entry.debit_minor) FILTER (WHERE opening), 0) AS opening_debit,
                       coalesce(sum(entry.credit_minor) FILTER (WHERE opening), 0) AS opening_credit,
                       coalesce(sum(entry.debit_minor - entry.credit_minor) FILTER (WHERE NOT imported), 0) AS other_net
                FROM ledger_entry entry
                JOIN ledger_transaction txn ON txn.tenant_id = entry.tenant_id AND txn.id = entry.txn_id
                JOIN ledger_account account ON account.tenant_id = entry.tenant_id AND account.id = entry.account_id
                CROSS JOIN LATERAL (SELECT
                        txn.source_type = ? AND txn.source_ref = ? AS opening,
                        txn.source_type = ? AND txn.source_ref = ANY(?) AS imported) flags
                WHERE account.code = ANY(?) AND txn.txn_date <= ?
                GROUP BY account.code, txn.txn_date
                ORDER BY account.code, txn.txn_date
                """,
                (row, number) -> new DailyTotal(
                        row.getString("code"),
                        row.getObject("txn_date", LocalDate.class),
                        row.getLong("debit"),
                        row.getLong("credit"),
                        row.getLong("opening_debit"),
                        row.getLong("opening_credit"),
                        row.getLong("other_net")),
                source.sourceType(),
                // A key no transaction has, so an import without an opening journal matches nothing here.
                source.openingKey() == null ? "" : source.openingKey(),
                source.sourceType(),
                textArray(refs(source)),
                textArray(accountCodes),
                through);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<AccountPosition> accountPositions(UUID tenantId, LocalDate date, LocalDate yearStart) {
        tenantSql.setTenant(tenantId);
        return jdbc.query(
                """
                SELECT account.code, account.type,
                       coalesce(sum(entry.debit_minor - entry.credit_minor), 0) AS before_date,
                       coalesce(sum(entry.debit_minor - entry.credit_minor) FILTER (WHERE txn.txn_date < ?), 0)
                           AS before_year
                FROM ledger_account account
                LEFT JOIN (ledger_entry entry
                           JOIN ledger_transaction txn
                             ON txn.tenant_id = entry.tenant_id AND txn.id = entry.txn_id AND txn.txn_date < ?)
                  ON entry.tenant_id = account.tenant_id AND entry.account_id = account.id
                GROUP BY account.code, account.type
                ORDER BY account.code COLLATE "C"
                """,
                (row, number) -> new AccountPosition(
                        row.getString("code"),
                        row.getString("type"),
                        row.getLong("before_date"),
                        row.getLong("before_year")),
                yearStart,
                date);
    }

    private static Set<String> refs(ImportedSource source) {
        Set<String> refs = new HashSet<>(source.voucherKeys());
        if (source.openingKey() != null) {
            refs.add(source.openingKey());
        }
        return refs;
    }

    private Array textArray(Collection<String> values) {
        return jdbc.execute((ConnectionCallback<Array>) connection ->
                connection.createArrayOf("text", values.toArray(String[]::new)));
    }
}
