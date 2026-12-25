package com.societix.treasury.data;

import com.societix.treasury.domain.LedgerReports;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Read-only queries behind the SOC-110 ledger reports. Row-level security scopes every query. */
@Repository
public class LedgerReportRepository {

    /** An account, with the sign that turns debit minus credit into its normal-side balance. */
    public record AccountRow(long id, String code, String name, String type, int sign) {}

    /** One TDS row before the PAN is decrypted. */
    public record TdsRow(
            String section, UUID vendorId, String vendorName, byte[] panEncrypted, long payoutCount,
            BigInteger baseAmountMinor, BigInteger tdsWithheldMinor) {}

    /** Paise of GST input tax on executed payouts, by month. */
    public record GstRow(String month, BigInteger inputTaxMinor) {}

    /** One journal line of a day. */
    public record DayRow(
            UUID transactionId, String description, String sourceType, java.time.Instant postedAt,
            String accountCode, String accountName, BigInteger debitMinor, BigInteger creditMinor, String memo) {}

    private static final String SIGNED = "CASE a.normal_side WHEN 'D' THEN 1 ELSE -1 END";

    private final NamedParameterJdbcTemplate jdbc;

    public LedgerReportRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AccountRow> account(String code) {
        return jdbc.query(
                        "SELECT a.id, a.code, a.name, a.type, " + SIGNED + " AS sign FROM ledger_account a WHERE a.code = :code",
                        Map.of("code", code),
                        this::mapAccount)
                .stream()
                .findFirst();
    }

    public List<AccountRow> bookAccounts(String book) {
        return jdbc.query(
                "SELECT a.id, a.code, a.name, a.type, " + SIGNED + " AS sign FROM ledger_account a "
                        + "WHERE a.book = :book ORDER BY a.code",
                Map.of("book", book),
                this::mapAccount);
    }

    /** The account's normal-side balance from every journal dated before {@code before}. */
    public BigInteger balanceBefore(AccountRow account, LocalDate before) {
        return integer(jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(e.debit_minor - e.credit_minor), 0) * :sign
                FROM ledger_entry e
                JOIN ledger_transaction t ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                WHERE e.account_id = :account AND t.txn_date < :before
                """,
                new MapSqlParameterSource().addValue("sign", account.sign()).addValue("account", account.id())
                        .addValue("before", before),
                BigDecimal.class));
    }

    /**
     * Up to {@code limit} lines of the account dated {@code from} to {@code to}, in date and entry
     * order, after the cursor when one is given; each with the balance after it, starting from
     * {@code opening} on {@code from}.
     */
    public List<LedgerReports.LedgerLine> lines(
            AccountRow account, LocalDate from, LocalDate to, BigInteger opening, LocalDate afterDate,
            Long afterEntry, int limit) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("account", account.id())
                .addValue("from", from)
                .addValue("to", to)
                .addValue("sign", account.sign())
                .addValue("opening", new BigDecimal(opening))
                .addValue("afterDate", afterDate == null ? from.minusDays(1) : afterDate)
                .addValue("afterEntry", afterEntry == null ? Long.MIN_VALUE : afterEntry)
                .addValue("limit", limit);
        return jdbc.query(
                """
                SELECT * FROM (
                    SELECT e.id AS entry_id, t.txn_date, t.id AS txn_id, t.description, e.debit_minor,
                           e.credit_minor, e.memo,
                           CAST(:opening AS NUMERIC) + :sign * SUM(e.debit_minor - e.credit_minor)
                               OVER (ORDER BY t.txn_date, e.id ROWS UNBOUNDED PRECEDING) AS running
                    FROM ledger_entry e
                    JOIN ledger_transaction t ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                    WHERE e.account_id = :account AND t.txn_date BETWEEN :from AND :to
                ) ledger
                WHERE (txn_date, entry_id) > (CAST(:afterDate AS DATE), CAST(:afterEntry AS BIGINT))
                ORDER BY txn_date, entry_id
                LIMIT :limit
                """,
                parameters,
                (result, row) -> new LedgerReports.LedgerLine(
                        result.getLong("entry_id"),
                        result.getObject("txn_date", LocalDate.class),
                        result.getObject("txn_id", UUID.class),
                        result.getString("description"),
                        BigInteger.valueOf(result.getLong("debit_minor")),
                        BigInteger.valueOf(result.getLong("credit_minor")),
                        result.getString("memo"),
                        integer(result.getBigDecimal("running"))));
    }

    /** The account's normal-side movement dated {@code from} to {@code to}. */
    public BigInteger movement(AccountRow account, LocalDate from, LocalDate to) {
        return integer(jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(e.debit_minor - e.credit_minor), 0) * :sign
                FROM ledger_entry e
                JOIN ledger_transaction t ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                WHERE e.account_id = :account AND t.txn_date BETWEEN :from AND :to
                """,
                new MapSqlParameterSource().addValue("sign", account.sign()).addValue("account", account.id())
                        .addValue("from", from).addValue("to", to),
                BigDecimal.class));
    }

    public List<DayRow> day(LocalDate date) {
        return jdbc.query(
                """
                SELECT t.id, t.description, t.source_type, t.posted_at, a.code, a.name, e.debit_minor, e.credit_minor,
                       e.memo
                FROM ledger_transaction t
                JOIN ledger_entry e ON e.tenant_id = t.tenant_id AND e.txn_id = t.id
                JOIN ledger_account a ON a.tenant_id = e.tenant_id AND a.id = e.account_id
                WHERE t.txn_date = :date
                ORDER BY t.posted_at, t.id, e.id
                """,
                Map.of("date", date),
                (result, row) -> new DayRow(
                        result.getObject("id", UUID.class),
                        result.getString("description"),
                        result.getString("source_type"),
                        result.getTimestamp("posted_at").toInstant(),
                        result.getString("code"),
                        result.getString("name"),
                        BigInteger.valueOf(result.getLong("debit_minor")),
                        BigInteger.valueOf(result.getLong("credit_minor")),
                        result.getString("memo")));
    }

    /** TDS on payouts executed with a payout date from {@code from} to {@code to}. */
    public List<TdsRow> tds(LocalDate from, LocalDate to) {
        return jdbc.query(
                """
                SELECT COALESCE(v.tds_section_default, 'UNSPECIFIED') AS section, v.id, v.legal_name, v.pan_enc,
                       count(*) AS payouts, SUM(p.base_amount_minor) AS base, SUM(p.tds_withheld_minor) AS tds
                FROM vendor_payout p
                JOIN vendor v ON v.tenant_id = p.tenant_id AND v.id = p.vendor_id
                WHERE p.status = 'EXECUTED' AND p.tds_withheld_minor > 0 AND p.payout_date BETWEEN :from AND :to
                GROUP BY 1, v.id, v.legal_name, v.pan_enc
                ORDER BY 1, v.legal_name, v.id
                """,
                Map.of("from", from, "to", to),
                (result, row) -> new TdsRow(
                        result.getString("section"),
                        result.getObject("id", UUID.class),
                        result.getString("legal_name"),
                        result.getBytes("pan_enc"),
                        result.getLong("payouts"),
                        integer(result.getBigDecimal("base")),
                        integer(result.getBigDecimal("tds"))));
    }

    public List<GstRow> gstInput(LocalDate from, LocalDate to) {
        return jdbc.query(
                """
                SELECT to_char(p.payout_date, 'YYYY-MM') AS month, SUM(p.gst_input_tax_minor) AS input
                FROM vendor_payout p
                WHERE p.status = 'EXECUTED' AND p.payout_date BETWEEN :from AND :to
                GROUP BY 1 ORDER BY 1
                """,
                Map.of("from", from, "to", to),
                (result, row) -> new GstRow(result.getString("month"), integer(result.getBigDecimal("input"))));
    }

    /** By code: debit and credit before {@code from}, and debit and credit from {@code from} to {@code to}. */
    public Map<String, BigInteger[]> yearActivity(LocalDate from, LocalDate to, Map<String, String[]> names) {
        Map<String, BigInteger[]> totals = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT a.code, a.name, a.type,
                       COALESCE(SUM(e.debit_minor) FILTER (WHERE t.txn_date < :from), 0) AS od,
                       COALESCE(SUM(e.credit_minor) FILTER (WHERE t.txn_date < :from), 0) AS oc,
                       COALESCE(SUM(e.debit_minor) FILTER (WHERE t.txn_date BETWEEN :from AND :to), 0) AS md,
                       COALESCE(SUM(e.credit_minor) FILTER (WHERE t.txn_date BETWEEN :from AND :to), 0) AS mc
                FROM ledger_account a
                JOIN ledger_entry e ON e.tenant_id = a.tenant_id AND e.account_id = a.id
                JOIN ledger_transaction t ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
                WHERE t.txn_date <= :to
                GROUP BY a.code, a.name, a.type
                ORDER BY a.code
                """,
                Map.of("from", from, "to", to),
                (org.springframework.jdbc.core.RowCallbackHandler) result -> {
                    names.put(result.getString("code"), new String[] {result.getString("name"), result.getString("type")});
                    totals.put(result.getString("code"), new BigInteger[] {
                        integer(result.getBigDecimal("od")), integer(result.getBigDecimal("oc")),
                        integer(result.getBigDecimal("md")), integer(result.getBigDecimal("mc"))
                    });
                });
        return totals;
    }

    private AccountRow mapAccount(ResultSet result, int row) throws SQLException {
        return new AccountRow(
                result.getLong("id"), result.getString("code"), result.getString("name"), result.getString("type"),
                result.getInt("sign"));
    }

    private static BigInteger integer(BigDecimal value) {
        return value == null ? BigInteger.ZERO : value.toBigIntegerExact();
    }
}
