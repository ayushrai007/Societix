package com.societix.treasury.data;

import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.LedgerVoucher;
import com.societix.treasury.domain.PostingPeriod;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Manual vouchers and their lines (SOC-109). Row-level security scopes every query. */
@Repository
public class LedgerVoucherRepository {

    private static final String COLUMNS = """
            voucher.id, voucher.voucher_type, voucher.voucher_date, voucher.narration, voucher.status,
            voucher.maker_id, voucher.created_at, voucher.reverses_voucher_id, voucher.checker_id,
            voucher.decided_at, voucher.rejection_reason, voucher.ledger_transaction_id,
            voucher.financial_year_start, voucher.voucher_number,
            (SELECT reversal.id FROM ledger_voucher reversal
             WHERE reversal.tenant_id = voucher.tenant_id AND reversal.reverses_voucher_id = voucher.id
               AND reversal.status <> 'REJECTED') AS reversed_by
            """;

    private final JdbcTemplate jdbc;

    public LedgerVoucherRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a draft and its lines; {@code accounts} maps each line's account code to its id. */
    public void insertDraft(UUID tenantId, LedgerVoucher voucher, Map<String, Long> accounts) {
        jdbc.update(
                """
                INSERT INTO ledger_voucher(id, tenant_id, voucher_type, voucher_date, narration, maker_id,
                    created_at, reverses_voucher_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                voucher.id(),
                tenantId,
                voucher.type().name(),
                voucher.date(),
                voucher.narration(),
                voucher.makerId(),
                java.sql.Timestamp.from(voucher.createdAt()),
                voucher.reversesVoucherId());
        int lineNumber = 1;
        for (JournalLine line : voucher.lines()) {
            jdbc.update(
                    """
                    INSERT INTO ledger_voucher_line(tenant_id, voucher_id, line_number, account_id,
                        debit_minor, credit_minor, memo)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    tenantId,
                    voucher.id(),
                    lineNumber++,
                    accounts.get(line.accountCode()),
                    line.debitMinor(),
                    line.creditMinor(),
                    line.memo());
        }
    }

    public Optional<LedgerVoucher> findById(UUID id) {
        return one("voucher.id = ?", id);
    }

    /** The voucher, locked until the transaction ends. */
    public Optional<LedgerVoucher> lock(UUID id) {
        jdbc.query("SELECT 1 FROM ledger_voucher WHERE id = ? FOR UPDATE", result -> {}, id);
        return findById(id);
    }

    /** Newest first; {@code status} null for every status. */
    public List<LedgerVoucher> page(LedgerVoucher.Status status, int limit, int offset) {
        List<Object> arguments = new ArrayList<>();
        String where = "";
        if (status != null) {
            where = "WHERE voucher.status = ?";
            arguments.add(status.name());
        }
        arguments.add(limit);
        arguments.add(offset);
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM ledger_voucher voucher " + where
                        + " ORDER BY voucher.created_at DESC, voucher.id LIMIT ? OFFSET ?",
                this::map,
                arguments.toArray());
    }

    /** Ids of the active accounts among the lines' codes, by code. */
    public Map<String, Long> activeAccounts(List<JournalLine> lines) {
        Map<String, Long> accounts = new java.util.HashMap<>();
        String[] codes = lines.stream().map(JournalLine::accountCode).distinct().toArray(String[]::new);
        jdbc.query(
                "SELECT code, id FROM ledger_account WHERE code = ANY (?) AND active",
                prepared -> prepared.setArray(1, prepared.getConnection().createArrayOf("text", codes)),
                result -> {
                    accounts.put(result.getString("code"), result.getLong("id"));
                });
        return accounts;
    }

    /** The next number in the series, under the series row's lock. */
    public int nextNumber(UUID tenantId, LedgerVoucher.Type type, LocalDate financialYearStart) {
        return jdbc.queryForObject(
                """
                INSERT INTO ledger_voucher_series AS series(tenant_id, voucher_type, financial_year_start, last_number)
                VALUES (?, ?, ?, 1)
                ON CONFLICT (tenant_id, voucher_type, financial_year_start)
                DO UPDATE SET last_number = series.last_number + 1
                RETURNING last_number
                """,
                Integer.class,
                tenantId,
                type.name(),
                financialYearStart);
    }

    /** Posts the voucher's journal and returns its id. */
    public UUID insertJournal(
            UUID tenantId,
            LedgerVoucher voucher,
            PostingPeriod period,
            LocalDate financialYearStart,
            String number,
            UUID checkerId,
            UUID reversesTransactionId) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO ledger_transaction(id, tenant_id, txn_date, description, source_type, source_ref,
                    idempotency_key, reverses_txn, period_id, posted_by, entry_kind, voucher_type,
                    voucher_financial_year, voucher_number)
                VALUES (?, ?, ?, ?, 'VOUCHER', ?, ?, ?, ?, ?, 'ORDINARY', ?, ?, ?)
                """,
                id,
                tenantId,
                period.postingDate(),
                number + ": " + voucher.narration(),
                voucher.id().toString(),
                "voucher:" + voucher.id(),
                reversesTransactionId,
                period.periodId(),
                checkerId.toString(),
                voucher.type().name(),
                financialYearStart,
                number);
        jdbc.update(
                """
                INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor, memo)
                SELECT tenant_id, ?, account_id, debit_minor, credit_minor, memo
                FROM ledger_voucher_line WHERE voucher_id = ? ORDER BY line_number
                """,
                id,
                voucher.id());
        return id;
    }

    /** False when a line's account is no longer active. */
    public boolean linesUseActiveAccounts(UUID voucherId) {
        return Boolean.FALSE.equals(jdbc.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM ledger_voucher_line line
                    JOIN ledger_account account ON account.tenant_id = line.tenant_id AND account.id = line.account_id
                    WHERE line.voucher_id = ? AND NOT account.active)
                """,
                Boolean.class,
                voucherId));
    }

    public void markPosted(
            UUID voucherId, UUID checkerId, Instant at, UUID transactionId, LocalDate financialYearStart, String number) {
        jdbc.update(
                """
                UPDATE ledger_voucher SET status = 'POSTED', checker_id = ?, decided_at = ?,
                    ledger_transaction_id = ?, financial_year_start = ?, voucher_number = ?
                WHERE id = ? AND status = 'DRAFT'
                """,
                checkerId,
                java.sql.Timestamp.from(at),
                transactionId,
                financialYearStart,
                number,
                voucherId);
    }

    public void markRejected(UUID voucherId, UUID deciderId, Instant at, String reason) {
        jdbc.update(
                """
                UPDATE ledger_voucher SET status = 'REJECTED', checker_id = ?, decided_at = ?, rejection_reason = ?
                WHERE id = ? AND status = 'DRAFT'
                """,
                deciderId,
                java.sql.Timestamp.from(at),
                reason,
                voucherId);
    }

    private Optional<LedgerVoucher> one(String predicate, Object argument) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ledger_voucher voucher WHERE " + predicate, this::map, argument)
                .stream()
                .findFirst();
    }

    private LedgerVoucher map(ResultSet result, int rowNumber) throws SQLException {
        UUID id = result.getObject("id", UUID.class);
        return new LedgerVoucher(
                id,
                LedgerVoucher.Type.valueOf(result.getString("voucher_type")),
                result.getObject("voucher_date", LocalDate.class),
                result.getString("narration"),
                LedgerVoucher.Status.valueOf(result.getString("status")),
                result.getObject("maker_id", UUID.class),
                AccountingPeriodRepository.instant(result, "created_at"),
                result.getObject("reverses_voucher_id", UUID.class),
                result.getObject("checker_id", UUID.class),
                AccountingPeriodRepository.instant(result, "decided_at"),
                result.getString("rejection_reason"),
                result.getObject("ledger_transaction_id", UUID.class),
                result.getObject("financial_year_start", LocalDate.class),
                result.getString("voucher_number"),
                result.getObject("reversed_by", UUID.class),
                lines(id));
    }

    private List<JournalLine> lines(UUID voucherId) {
        return jdbc.query(
                """
                SELECT account.code, line.debit_minor, line.credit_minor, line.memo
                FROM ledger_voucher_line line
                JOIN ledger_account account ON account.tenant_id = line.tenant_id AND account.id = line.account_id
                WHERE line.voucher_id = ? ORDER BY line.line_number
                """,
                (result, rowNumber) -> new JournalLine(
                        result.getString("code"),
                        result.getLong("debit_minor"),
                        result.getLong("credit_minor"),
                        result.getString("memo")),
                voucherId);
    }
}
