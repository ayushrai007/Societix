package com.societix.migration.imports;

import com.societix.migration.imports.VerificationCalculator.Line;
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

/** Verification runs and their lines (SOC-202). Row-level security scopes every query. */
@Repository
class ImportVerificationRepository {

    private static final String RUN_COLUMNS = """
            run.id, run.job_id, run.run_number, run.status, run.version, run.file_sha256, run.opening_date,
            run.last_date, run.run_on, run.line_count, run.matched_count, run.mismatched_count,
            run.unverifiable_count, run.created_by, run.created_at, run.accepted_by, run.accepted_at,
            run.acceptance_reason,
            NOT EXISTS (SELECT 1 FROM import_verification_run later
                        WHERE later.job_id = run.job_id AND later.run_number > run.run_number) AS latest
            """;

    private final JdbcTemplate jdbc;

    ImportVerificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    int nextRunNumber(UUID jobId) {
        return jdbc.queryForObject(
                "SELECT coalesce(max(run_number), 0) + 1 FROM import_verification_run WHERE job_id = ?",
                Integer.class, jobId);
    }

    void insert(UUID tenantId, VerificationRun run, List<Line> lines) {
        jdbc.update(
                """
                INSERT INTO import_verification_run(id, tenant_id, job_id, run_number, status, file_sha256,
                    opening_date, last_date, run_on, line_count, matched_count, mismatched_count,
                    unverifiable_count, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                run.id(), tenantId, run.jobId(), run.runNumber(), run.status().name(), run.fileSha256(),
                run.openingDate(), run.lastDate(), run.runOn(), run.lineCount(), run.matchedCount(),
                run.mismatchedCount(), run.unverifiableCount(), run.createdBy());
        List<Object[]> rows = new ArrayList<>();
        for (int position = 0; position < lines.size(); position++) {
            Line line = lines.get(position);
            rows.add(new Object[] {
                tenantId, run.id(), position, line.checkpoint().name(), line.fromDate(), line.asOfDate(),
                line.accountCode(), line.sourceLedger(), line.sourceDebitMinor(), line.sourceCreditMinor(),
                line.sourceBalanceMinor(), line.ledgerDebitMinor(), line.ledgerCreditMinor(),
                line.ledgerBalanceMinor(), line.otherBalanceMinor(), line.differenceMinor(), line.status().name(),
                line.reason() == null ? null : line.reason().name()
            });
        }
        jdbc.batchUpdate(
                """
                INSERT INTO import_verification_line(tenant_id, run_id, position, checkpoint, from_date, as_of_date,
                    account_code, source_ledger, source_debit_minor, source_credit_minor, source_balance_minor,
                    ledger_debit_minor, ledger_credit_minor, ledger_balance_minor, other_balance_minor,
                    difference_minor, status, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows);
    }

    Optional<VerificationRun> find(UUID jobId, UUID runId) {
        return jdbc.query("SELECT " + RUN_COLUMNS + " FROM import_verification_run run WHERE run.job_id = ? AND run.id = ?",
                        this::run, jobId, runId)
                .stream().findFirst();
    }

    Optional<VerificationRun> findById(UUID runId) {
        return jdbc.query("SELECT " + RUN_COLUMNS + " FROM import_verification_run run WHERE run.id = ?", this::run, runId)
                .stream().findFirst();
    }

    /** The job's latest run, if it has one. */
    Optional<UUID> latestRunId(UUID jobId) {
        return jdbc.queryForList(
                        "SELECT id FROM import_verification_run WHERE job_id = ? ORDER BY run_number DESC LIMIT 1",
                        UUID.class, jobId)
                .stream().findFirst();
    }

    /** Keeps the reason a sign-off round was opened for; a round already recorded keeps its first row. */
    void insertAcceptanceRequest(UUID tenantId, UUID roundId, UUID runId, UUID requestedBy, String reason) {
        jdbc.update(
                """
                INSERT INTO import_verification_acceptance_request(tenant_id, round_id, run_id, requested_by, reason)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """,
                tenantId, roundId, runId, requestedBy, reason);
    }

    Optional<AcceptanceRequest> acceptanceRequest(UUID roundId) {
        return jdbc.query(
                        "SELECT requested_by, reason, requested_at FROM import_verification_acceptance_request "
                                + "WHERE round_id = ?",
                        (row, number) -> new AcceptanceRequest(row.getObject("requested_by", UUID.class),
                                row.getString("reason"), instant(row, "requested_at")),
                        roundId)
                .stream().findFirst();
    }

    /** Who asked for a run's differences to be accepted through a sign-off round, and why. */
    record AcceptanceRequest(UUID requestedBy, String reason, Instant requestedAt) {}

    /** Locks the run until the transaction ends, so two acceptances run one at a time. */
    Optional<VerificationRun> lock(UUID jobId, UUID runId) {
        jdbc.query("SELECT id FROM import_verification_run WHERE job_id = ? AND id = ? FOR UPDATE",
                (row, number) -> row.getObject("id", UUID.class), jobId, runId);
        return find(jobId, runId);
    }

    /** Runs of the job, newest first, after the given run number. */
    List<VerificationRun> page(UUID jobId, Integer beforeRunNumber, int limit) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM import_verification_run run WHERE run.job_id = ? "
                        + "AND run.run_number < ? ORDER BY run.run_number DESC LIMIT ?",
                this::run, jobId, beforeRunNumber == null ? Integer.MAX_VALUE : beforeRunNumber, limit);
    }

    void accept(UUID runId, UUID acceptedBy, String reason) {
        jdbc.update(
                "UPDATE import_verification_run SET status = 'ACCEPTED', accepted_by = ?, accepted_at = now(), "
                        + "acceptance_reason = ? WHERE id = ?",
                acceptedBy, reason, runId);
    }

    /** Committed jobs whose latest run is not VERIFIED or ACCEPTED, including jobs never verified. */
    List<UnverifiedJob> unverifiedCommittedJobs() {
        return jdbc.query(
                """
                SELECT job.id, job.kind, job.first_date, job.last_date,
                       (SELECT run.status FROM import_verification_run run
                        WHERE run.job_id = job.id ORDER BY run.run_number DESC LIMIT 1) AS latest_status
                FROM import_job job
                WHERE job.status = 'COMMITTED'
                """,
                (row, number) -> new UnverifiedJob(
                        row.getObject("id", UUID.class),
                        ImportKind.valueOf(row.getString("kind")),
                        row.getObject("first_date", LocalDate.class),
                        row.getObject("last_date", LocalDate.class),
                        row.getString("latest_status")))
                .stream()
                .filter(job -> !"VERIFIED".equals(job.latestStatus()) && !"ACCEPTED".equals(job.latestStatus()))
                .toList();
    }

    record UnverifiedJob(UUID id, ImportKind kind, LocalDate firstDate, LocalDate lastDate, String latestStatus) {}

    List<VerificationLine> linePage(UUID runId, String status, Integer afterPosition, int limit) {
        return jdbc.query(
                """
                SELECT * FROM import_verification_line
                WHERE run_id = ? AND position > ? AND (?::text IS NULL OR status = ?::text)
                ORDER BY position LIMIT ?
                """,
                this::line, runId, afterPosition == null ? -1 : afterPosition, status, status, limit);
    }

    private VerificationRun run(ResultSet row, int number) throws SQLException {
        return new VerificationRun(
                row.getObject("id", UUID.class),
                row.getObject("job_id", UUID.class),
                row.getInt("run_number"),
                VerificationRun.Status.valueOf(row.getString("status")),
                row.getLong("version"),
                row.getString("file_sha256"),
                row.getObject("opening_date", LocalDate.class),
                row.getObject("last_date", LocalDate.class),
                row.getObject("run_on", LocalDate.class),
                row.getInt("line_count"),
                row.getInt("matched_count"),
                row.getInt("mismatched_count"),
                row.getInt("unverifiable_count"),
                row.getObject("created_by", UUID.class),
                instant(row, "created_at"),
                row.getObject("accepted_by", UUID.class),
                instant(row, "accepted_at"),
                row.getString("acceptance_reason"),
                row.getBoolean("latest"));
    }

    private VerificationLine line(ResultSet row, int number) throws SQLException {
        String reason = row.getString("reason");
        return new VerificationLine(
                row.getInt("position"),
                VerificationCalculator.Checkpoint.valueOf(row.getString("checkpoint")),
                row.getObject("from_date", LocalDate.class),
                row.getObject("as_of_date", LocalDate.class),
                row.getString("account_code"),
                row.getString("source_ledger"),
                (Long) row.getObject("source_debit_minor"),
                (Long) row.getObject("source_credit_minor"),
                (Long) row.getObject("source_balance_minor"),
                (Long) row.getObject("ledger_debit_minor"),
                (Long) row.getObject("ledger_credit_minor"),
                (Long) row.getObject("ledger_balance_minor"),
                (Long) row.getObject("other_balance_minor"),
                (Long) row.getObject("difference_minor"),
                VerificationCalculator.LineStatus.valueOf(row.getString("status")),
                reason == null ? null : VerificationCalculator.Reason.valueOf(reason));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
