package com.societix.migration.imports;

import com.societix.migration.source.ReadError;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Import jobs, their source ledgers and their read errors. Row-level security scopes every query. */
@Repository
class ImportJobRepository {

    private static final String JOB_COLUMNS = """
            id, kind, status, version, file_sha256, file_size_bytes, complete, ledger_count, voucher_count,
            cancelled_voucher_count, error_count, opening_balance_difference_minor, first_date, last_date,
            created_by, created_at, committed_by, committed_at, posted_journal_count, already_posted_journal_count
            """;

    private final JdbcTemplate jdbc;

    ImportJobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID tenantId, ImportJob job, List<LedgerMapping> ledgers, List<ReadError> errors) {
        jdbc.update(
                """
                INSERT INTO import_job(id, tenant_id, kind, file_sha256, file_size_bytes, complete, ledger_count,
                    voucher_count, cancelled_voucher_count, error_count, opening_balance_difference_minor,
                    first_date, last_date, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                job.id(), tenantId, job.kind().name(), job.fileSha256(), job.fileSizeBytes(), job.complete(),
                job.ledgerCount(), job.voucherCount(), job.cancelledVoucherCount(), job.errorCount(),
                job.openingBalanceDifferenceMinor(), job.firstDate(), job.lastDate(), job.createdBy());
        List<Object[]> ledgerRows = new ArrayList<>();
        for (LedgerMapping ledger : ledgers) {
            ledgerRows.add(new Object[] {
                tenantId, job.id(), ledger.sourceName(), ledger.openingBalanceMinor(), ledger.voucherCount()
            });
        }
        jdbc.batchUpdate(
                "INSERT INTO import_ledger_mapping(tenant_id, job_id, source_name, opening_balance_minor, voucher_count) "
                        + "VALUES (?, ?, ?, ?, ?)",
                ledgerRows);
        List<Object[]> errorRows = new ArrayList<>();
        for (int position = 0; position < errors.size(); position++) {
            ReadError error = errors.get(position);
            errorRows.add(new Object[] {tenantId, job.id(), position, error.location(), error.message()});
        }
        jdbc.batchUpdate(
                "INSERT INTO import_row_error(tenant_id, job_id, position, location, message) VALUES (?, ?, ?, ?, ?)",
                errorRows);
    }

    Optional<ImportJob> find(UUID id) {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM import_job WHERE id = ?", this::job, id)
                .stream().findFirst();
    }

    /** The society's committed jobs, newest commit first (SOC-203 finds the cut-over date among them). */
    List<ImportJob> committed() {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM import_job WHERE status = 'COMMITTED' "
                + "ORDER BY committed_at DESC, id DESC", this::job);
    }

    /** Locks the job until the transaction ends, so mapping and commit run one at a time. */
    Optional<ImportJob> lock(UUID id) {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM import_job WHERE id = ? FOR UPDATE", this::job, id)
                .stream().findFirst();
    }

    /** The trigger raises the version by one. */
    void touch(UUID id) {
        jdbc.update("UPDATE import_job SET status = status WHERE id = ?", id);
    }

    void markCommitted(UUID id, UUID committedBy, int posted, int alreadyPosted) {
        jdbc.update(
                """
                UPDATE import_job SET status = 'COMMITTED', committed_by = ?, committed_at = now(),
                    posted_journal_count = ?, already_posted_journal_count = ?
                WHERE id = ?
                """,
                committedBy, posted, alreadyPosted, id);
    }

    List<LedgerMapping> ledgers(UUID jobId) {
        return jdbc.query(
                "SELECT * FROM import_ledger_mapping WHERE job_id = ? ORDER BY source_name COLLATE \"C\"",
                this::ledger,
                jobId);
    }

    List<LedgerMapping> ledgerPage(UUID jobId, String after, int limit) {
        return jdbc.query(
                """
                SELECT * FROM import_ledger_mapping
                WHERE job_id = ? AND (?::text IS NULL OR source_name COLLATE "C" > ?::text COLLATE "C")
                ORDER BY source_name COLLATE "C" LIMIT ?
                """,
                this::ledger,
                jobId, after, after, limit);
    }

    int unmappedRequiredCount(UUID jobId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM import_ledger_mapping WHERE job_id = ? AND target_kind IS NULL "
                        + "AND (opening_balance_minor <> 0 OR voucher_count > 0)",
                Integer.class,
                jobId);
    }

    void clearMappings(UUID jobId) {
        jdbc.update(
                "UPDATE import_ledger_mapping SET target_kind = NULL, account_code = NULL, unit_id = NULL, "
                        + "bill_head = NULL WHERE job_id = ?",
                jobId);
    }

    void map(UUID jobId, String sourceName, MappingTarget target, String accountCode, UUID unitId, String billHead) {
        jdbc.update(
                "UPDATE import_ledger_mapping SET target_kind = ?, account_code = ?, unit_id = ?, bill_head = ? "
                        + "WHERE job_id = ? AND source_name = ?",
                target.name(), accountCode, unitId, billHead, jobId, sourceName);
    }

    boolean unitExists(UUID unitId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM society_unit WHERE id = ?)", Boolean.class, unitId));
    }

    record ErrorRow(int position, String location, String message) {}

    List<ErrorRow> errorPage(UUID jobId, Integer afterPosition, int limit) {
        return jdbc.query(
                "SELECT position, location, message FROM import_row_error WHERE job_id = ? AND position > ? "
                        + "ORDER BY position LIMIT ?",
                (row, number) -> new ErrorRow(row.getInt("position"), row.getString("location"), row.getString("message")),
                jobId, afterPosition == null ? -1 : afterPosition, limit);
    }

    private ImportJob job(ResultSet row, int number) throws SQLException {
        return new ImportJob(
                row.getObject("id", UUID.class),
                ImportKind.valueOf(row.getString("kind")),
                ImportStatus.valueOf(row.getString("status")),
                row.getLong("version"),
                row.getString("file_sha256"),
                row.getLong("file_size_bytes"),
                row.getBoolean("complete"),
                row.getInt("ledger_count"),
                row.getInt("voucher_count"),
                row.getInt("cancelled_voucher_count"),
                row.getInt("error_count"),
                row.getLong("opening_balance_difference_minor"),
                row.getObject("first_date", LocalDate.class),
                row.getObject("last_date", LocalDate.class),
                row.getObject("created_by", UUID.class),
                instant(row, "created_at"),
                row.getObject("committed_by", UUID.class),
                instant(row, "committed_at"),
                (Integer) row.getObject("posted_journal_count"),
                (Integer) row.getObject("already_posted_journal_count"));
    }

    private LedgerMapping ledger(ResultSet row, int number) throws SQLException {
        String target = row.getString("target_kind");
        return new LedgerMapping(
                row.getString("source_name"),
                row.getLong("opening_balance_minor"),
                row.getInt("voucher_count"),
                target == null ? null : MappingTarget.valueOf(target),
                row.getString("account_code"),
                row.getObject("unit_id", UUID.class),
                row.getString("bill_head"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
