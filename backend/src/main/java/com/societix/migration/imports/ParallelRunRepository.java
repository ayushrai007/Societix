package com.societix.migration.imports;

import com.societix.migration.imports.ParallelRunCalculator.Line;
import com.societix.migration.imports.ParallelRunCalculator.Totals;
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

/** Parallel runs, their comparisons and the comparison lines (SOC-203). Row-level security scopes every query. */
@Repository
class ParallelRunRepository {

    private static final String RUN_COLUMNS = """
            run.id, run.import_job_id, run.status, run.version, run.cutover_date, run.starts_on, run.ends_on,
            run.started_by, run.started_at, run.switched_over_on, run.switched_over_by, run.switched_over_at,
            latest.id AS latest_id, latest.comparison_number AS latest_number, latest.status AS latest_status,
            latest.through_date AS latest_through, latest.ledger_digest AS latest_ledger_digest
            """;
    private static final String RUN_FROM = """
            parallel_run run
            LEFT JOIN LATERAL (SELECT id, comparison_number, status, through_date, ledger_digest FROM parallel_comparison
                               WHERE run_id = run.id ORDER BY comparison_number DESC LIMIT 1) latest ON true
            """;
    private static final String COMPARISON_COLUMNS = """
            comparison.id, comparison.run_id, comparison.comparison_number, comparison.source_kind,
            comparison.status, comparison.file_sha256, comparison.file_size_bytes, comparison.from_date,
            comparison.through_date, comparison.range_entry_count, comparison.later_entry_count,
            comparison.compared_on, comparison.line_count, comparison.matched_count, comparison.mismatched_count,
            comparison.unverifiable_count, comparison.created_by, comparison.created_at,
            NOT EXISTS (SELECT 1 FROM parallel_comparison later
                        WHERE later.run_id = comparison.run_id
                          AND later.comparison_number > comparison.comparison_number) AS latest
            """;

    private final JdbcTemplate jdbc;

    ParallelRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes the cut-over date of one society until the transaction ends: starting a run and committing
     * an import take it, so an import cannot land after a cut-over date that a run is reading.
     */
    void lockCutover(UUID tenantId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('migration-cutover:' || ?, 0))",
                Object.class, tenantId.toString());
    }

    /** The cut-over date of the society's run, running or switched over, if it has one. */
    Optional<LocalDate> cutoverDate() {
        return jdbc.query("SELECT cutover_date FROM parallel_run ORDER BY started_at LIMIT 1",
                        (row, number) -> row.getObject("cutover_date", LocalDate.class))
                .stream().findFirst();
    }

    Optional<ParallelRun> withStatus(ParallelRun.Status status) {
        return jdbc.query("SELECT " + RUN_COLUMNS + " FROM " + RUN_FROM + " WHERE run.status = ?",
                        this::run, status.name())
                .stream().findFirst();
    }

    void insert(UUID tenantId, ParallelRun run) {
        jdbc.update(
                """
                INSERT INTO parallel_run(id, tenant_id, import_job_id, status, cutover_date, starts_on, ends_on,
                    started_by)
                VALUES (?, ?, ?, 'RUNNING', ?, ?, ?, ?)
                """,
                run.id(), tenantId, run.importJobId(), run.cutoverDate(), run.startsOn(), run.endsOn(),
                run.startedBy());
    }

    Optional<ParallelRun> find(UUID id) {
        return jdbc.query("SELECT " + RUN_COLUMNS + " FROM " + RUN_FROM + " WHERE run.id = ?", this::run, id)
                .stream().findFirst();
    }

    /** Locks the run until the transaction ends, so its commands and comparisons run one at a time. */
    Optional<ParallelRun> lock(UUID id) {
        jdbc.query("SELECT id FROM parallel_run WHERE id = ? FOR UPDATE",
                (row, number) -> row.getObject("id", UUID.class), id);
        return find(id);
    }

    /** Runs newest first, started before the given run's start when a cursor is given. */
    List<ParallelRun> page(Instant beforeStartedAt, UUID beforeId, int limit) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM " + RUN_FROM
                        + " WHERE (?::timestamptz IS NULL OR (run.started_at, run.id) < (?::timestamptz, ?::uuid))"
                        + " ORDER BY run.started_at DESC, run.id DESC LIMIT ?",
                this::run,
                timestamp(beforeStartedAt), timestamp(beforeStartedAt), beforeId, limit);
    }

    void changeEndDate(UUID id, LocalDate endsOn) {
        jdbc.update("UPDATE parallel_run SET ends_on = ? WHERE id = ?", endsOn, id);
    }

    void switchOver(UUID id, LocalDate on, UUID by) {
        jdbc.update(
                "UPDATE parallel_run SET status = 'SWITCHED_OVER', switched_over_on = ?, switched_over_by = ?, "
                        + "switched_over_at = now() WHERE id = ?",
                on, by, id);
    }

    int nextComparisonNumber(UUID runId) {
        return jdbc.queryForObject(
                "SELECT coalesce(max(comparison_number), 0) + 1 FROM parallel_comparison WHERE run_id = ?",
                Integer.class, runId);
    }

    /** Stores the comparison, its lines and the digest of the ledger totals it compared. */
    void insertComparison(UUID tenantId, ParallelComparison comparison, List<Line> lines, String ledgerDigest) {
        jdbc.update(
                """
                INSERT INTO parallel_comparison(id, tenant_id, run_id, comparison_number, source_kind, status,
                    file_sha256, file_size_bytes, from_date, through_date, range_entry_count, later_entry_count,
                    compared_on, line_count, matched_count, mismatched_count, unverifiable_count, ledger_digest,
                    created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                comparison.id(), tenantId, comparison.runId(), comparison.comparisonNumber(),
                comparison.sourceKind().name(), comparison.status().name(), comparison.fileSha256(),
                comparison.fileSizeBytes(), comparison.fromDate(), comparison.throughDate(),
                comparison.rangeEntryCount(), comparison.laterEntryCount(), comparison.comparedOn(),
                comparison.lineCount(), comparison.matchedCount(), comparison.mismatchedCount(),
                comparison.unverifiableCount(), ledgerDigest, comparison.createdBy());
        List<Object[]> rows = new ArrayList<>();
        for (int position = 0; position < lines.size(); position++) {
            Line line = lines.get(position);
            Totals source = line.source();
            Totals societix = line.societix() == null ? new Totals(null, null, null, null) : line.societix();
            Totals difference = line.difference() == null ? new Totals(null, null, null, null) : line.difference();
            rows.add(new Object[] {
                tenantId, comparison.id(), position, line.scope().name(), line.accountCode(), line.sourceLedger(),
                source.openingMinor(), source.debitMinor(), source.creditMinor(), source.closingMinor(),
                societix.openingMinor(), societix.debitMinor(), societix.creditMinor(), societix.closingMinor(),
                difference.openingMinor(), difference.debitMinor(), difference.creditMinor(),
                difference.closingMinor(), line.status().name(), line.reason() == null ? null : line.reason().name()
            });
        }
        jdbc.batchUpdate(
                """
                INSERT INTO parallel_comparison_line(tenant_id, comparison_id, position, scope, account_code,
                    source_ledger, source_opening_minor, source_debit_minor, source_credit_minor,
                    source_closing_minor, societix_opening_minor, societix_debit_minor, societix_credit_minor,
                    societix_closing_minor, opening_difference_minor, debit_difference_minor,
                    credit_difference_minor, closing_difference_minor, status, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows);
    }

    Optional<ParallelComparison> findComparison(UUID runId, UUID comparisonId) {
        return jdbc.query(
                        "SELECT " + COMPARISON_COLUMNS + " FROM parallel_comparison comparison "
                                + "WHERE comparison.run_id = ? AND comparison.id = ?",
                        this::comparison, runId, comparisonId)
                .stream().findFirst();
    }

    /** Comparisons of the run, newest first, before the given comparison number. */
    List<ParallelComparison> comparisonPage(UUID runId, Integer beforeNumber, int limit) {
        return jdbc.query(
                "SELECT " + COMPARISON_COLUMNS + " FROM parallel_comparison comparison WHERE comparison.run_id = ? "
                        + "AND comparison.comparison_number < ? ORDER BY comparison.comparison_number DESC LIMIT ?",
                this::comparison, runId, beforeNumber == null ? Integer.MAX_VALUE : beforeNumber, limit);
    }

    List<ParallelComparisonLine> linePage(UUID comparisonId, String status, Integer afterPosition, int limit) {
        return jdbc.query(
                """
                SELECT * FROM parallel_comparison_line
                WHERE comparison_id = ? AND position > ? AND (?::text IS NULL OR status = ?::text)
                ORDER BY position LIMIT ?
                """,
                this::line, comparisonId, afterPosition == null ? -1 : afterPosition, status, status, limit);
    }

    private ParallelRun run(ResultSet row, int number) throws SQLException {
        UUID latestId = row.getObject("latest_id", UUID.class);
        return new ParallelRun(
                row.getObject("id", UUID.class),
                row.getObject("import_job_id", UUID.class),
                ParallelRun.Status.valueOf(row.getString("status")),
                row.getLong("version"),
                row.getObject("cutover_date", LocalDate.class),
                row.getObject("starts_on", LocalDate.class),
                row.getObject("ends_on", LocalDate.class),
                row.getObject("started_by", UUID.class),
                instant(row, "started_at"),
                row.getObject("switched_over_on", LocalDate.class),
                row.getObject("switched_over_by", UUID.class),
                instant(row, "switched_over_at"),
                latestId == null ? null : new ParallelRun.LatestComparison(
                        latestId,
                        row.getInt("latest_number"),
                        ParallelComparison.Status.valueOf(row.getString("latest_status")),
                        row.getObject("latest_through", LocalDate.class),
                        row.getString("latest_ledger_digest")));
    }

    private ParallelComparison comparison(ResultSet row, int number) throws SQLException {
        return new ParallelComparison(
                row.getObject("id", UUID.class),
                row.getObject("run_id", UUID.class),
                row.getInt("comparison_number"),
                ParallelSourceKind.valueOf(row.getString("source_kind")),
                ParallelComparison.Status.valueOf(row.getString("status")),
                row.getString("file_sha256"),
                row.getLong("file_size_bytes"),
                row.getObject("from_date", LocalDate.class),
                row.getObject("through_date", LocalDate.class),
                (Integer) row.getObject("range_entry_count"),
                (Integer) row.getObject("later_entry_count"),
                row.getObject("compared_on", LocalDate.class),
                row.getInt("line_count"),
                row.getInt("matched_count"),
                row.getInt("mismatched_count"),
                row.getInt("unverifiable_count"),
                row.getObject("created_by", UUID.class),
                instant(row, "created_at"),
                row.getBoolean("latest"));
    }

    private ParallelComparisonLine line(ResultSet row, int number) throws SQLException {
        String reason = row.getString("reason");
        Totals source = new Totals(
                (Long) row.getObject("source_opening_minor"), (Long) row.getObject("source_debit_minor"),
                (Long) row.getObject("source_credit_minor"), (Long) row.getObject("source_closing_minor"));
        Totals societix = row.getObject("societix_opening_minor") == null ? null : new Totals(
                (Long) row.getObject("societix_opening_minor"), (Long) row.getObject("societix_debit_minor"),
                (Long) row.getObject("societix_credit_minor"), (Long) row.getObject("societix_closing_minor"));
        Totals difference = row.getObject("opening_difference_minor") == null ? null : new Totals(
                (Long) row.getObject("opening_difference_minor"), (Long) row.getObject("debit_difference_minor"),
                (Long) row.getObject("credit_difference_minor"), (Long) row.getObject("closing_difference_minor"));
        return new ParallelComparisonLine(row.getInt("position"), new Line(
                ParallelRunCalculator.Scope.valueOf(row.getString("scope")),
                row.getString("account_code"),
                row.getString("source_ledger"),
                source,
                societix,
                difference,
                VerificationCalculator.LineStatus.valueOf(row.getString("status")),
                reason == null ? null : ParallelRunCalculator.Reason.valueOf(reason)));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
