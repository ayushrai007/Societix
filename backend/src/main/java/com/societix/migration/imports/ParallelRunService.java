package com.societix.migration.imports;

import com.societix.migration.imports.ParallelRunCalculator.Line;
import com.societix.migration.imports.VerificationCalculator.LineStatus;
import com.societix.migration.source.ReadError;
import com.societix.migration.source.SourceLedger;
import com.societix.migration.source.SourceReadResult;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.migration.source.TrialBalanceReader;
import com.societix.platform.BadRequestException;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import com.societix.treasury.posting.HistoryLedgerReads;
import com.societix.treasury.posting.HistoryLedgerReads.DailyTotal;
import com.societix.treasury.posting.PeriodCloseLock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-203: the parallel run before switching over from the old accounting system.
 *
 * <p>The full history is imported up to the cut-over date, the last imported date of the committed
 * imports. From the next day both systems keep the books. The treasurer uploads the old system's export
 * (read with the import readers and mapped with the cut-over import's mapping) or its trial balance, and
 * every comparison stores one line per account. The old system's entries are only compared: nothing here
 * posts to the ledger, and a history import cannot post after a run's cut-over date either. Once the latest
 * comparison is clean and runs through exactly the run's end date, the ledger still holds the totals that
 * comparison read, and every committed import is verified, the treasurer may switch over, which records the
 * date and changes nothing else.
 *
 * <p>Lock order of the switch-over: the run row, the society's cut-over lock, then the society's period lock
 * and the unclosed period rows through the end date ({@link PeriodCloseLock#holdPostingsThrough}). An import
 * commit takes its job row, then the cut-over lock, then its periods {@code FOR SHARE} as it posts; a
 * verification run or acceptance takes its job row, then the period lock; a close step takes the period
 * lock, then its period row; any other posting takes only its period row {@code FOR SHARE}. None of them
 * takes the run row, and each takes the shared locks in the same order, so none waits for the switch-over
 * in a cycle.
 */
@Service
public class ParallelRunService {

    private final TenantSql tenantSql;
    private final ParallelRunRepository runs;
    private final ImportJobRepository jobs;
    private final HistoryImportService imports;
    private final HistoryLedgerReads ledger;
    private final BusinessCalendar calendar;
    private final ImportVerificationRepository verifications;
    private final PeriodCloseLock periodLock;

    public ParallelRunService(
            TenantSql tenantSql,
            ParallelRunRepository runs,
            ImportJobRepository jobs,
            HistoryImportService imports,
            HistoryLedgerReads ledger,
            BusinessCalendar calendar,
            ImportVerificationRepository verifications,
            PeriodCloseLock periodLock) {
        this.tenantSql = tenantSql;
        this.runs = runs;
        this.jobs = jobs;
        this.imports = imports;
        this.ledger = ledger;
        this.calendar = calendar;
        this.verifications = verifications;
        this.periodLock = periodLock;
    }

    public record Page<T>(List<T> items, String nextCursor) {}

    /**
     * Starts the society's parallel run on the day after the cut-over date, ending {@code endsOn} or, when
     * none is given, after {@link ParallelRun#DEFAULT_LENGTH_DAYS} days.
     */
    @Transactional
    public ParallelRun start(UUID tenantId, UUID actorId, LocalDate endsOn) {
        tenantSql.setTenant(tenantId);
        runs.lockCutover(tenantId);
        if (runs.withStatus(ParallelRun.Status.SWITCHED_OVER).isPresent()) {
            throw conflict(ProblemCode.INVALID_TRANSITION, "The society has already switched over");
        }
        if (runs.withStatus(ParallelRun.Status.RUNNING).isPresent()) {
            throw conflict(ProblemCode.CONFLICT, "A parallel run is already running; change its end date instead");
        }
        ImportJob cutoverJob = null;
        LocalDate cutover = null;
        for (ImportJob job : jobs.committed()) {
            LocalDate last = lastImportedDate(tenantId, job);
            if (last != null && (cutover == null || last.isAfter(cutover))) {
                cutover = last;
                cutoverJob = job;
            }
        }
        if (cutoverJob == null) {
            throw conflict(ProblemCode.CONFLICT,
                    "No history import is committed; the parallel run starts the day after the last imported date");
        }
        LocalDate startsOn = cutover.plusDays(1);
        LocalDate end = endsOn != null ? endsOn : startsOn.plusDays(ParallelRun.DEFAULT_LENGTH_DAYS - 1);
        requireEndDate(startsOn, end);
        UUID id = UUID.randomUUID();
        runs.insert(tenantId, new ParallelRun(id, cutoverJob.id(), ParallelRun.Status.RUNNING, 0, cutover, startsOn,
                end, actorId, null, null, null, null, null));
        return runs.find(id).orElseThrow();
    }

    @Transactional
    public ParallelRun changeEndDate(UUID tenantId, UUID runId, long expectedVersion, LocalDate endsOn) {
        tenantSql.setTenant(tenantId);
        ParallelRun run = lockRunning(runId, expectedVersion);
        requireEndDate(run.startsOn(), endsOn);
        if (!endsOn.equals(run.endsOn())) {
            runs.changeEndDate(runId, endsOn);
        }
        return runs.find(runId).orElseThrow();
    }

    /**
     * Compares the old system's figures in {@code file} with Societix's, from the run's first day through
     * {@code through} (by default the end date, or today when that is earlier). Nothing is posted.
     */
    @Transactional
    public ParallelComparison compare(
            UUID tenantId, UUID actorId, UUID runId, ParallelSourceKind kind, byte[] file, LocalDate through) {
        tenantSql.setTenant(tenantId);
        // The run's lock numbers its comparisons one at a time.
        ParallelRun run = runs.lock(runId).orElseThrow(ParallelRunNotFoundException::new);
        requireRunning(run);
        LocalDate today = calendar.today(tenantId);
        LocalDate latest = run.endsOn().isBefore(today) ? run.endsOn() : today;
        LocalDate last;
        if (through == null) {
            if (latest.isBefore(run.startsOn())) {
                throw conflict(ProblemCode.CONFLICT,
                        "Nothing to compare yet: the parallel run starts on " + run.startsOn());
            }
            last = latest;
        } else {
            if (through.isBefore(run.startsOn()) || through.isAfter(latest)) {
                throw invalid("through must be from " + run.startsOn() + " to " + latest
                        + " (the run's first day to its end date, and not after today)");
            }
            last = through;
        }

        Map<String, String> accountOf = new HashMap<>();
        for (LedgerMapping mapping : jobs.ledgers(run.importJobId())) {
            if (mapping.mapped()) {
                accountOf.put(mapping.sourceName(), mapping.accountCode());
            }
        }
        Map<String, Long> opening = new HashMap<>();
        List<SourceVoucher> vouchers;
        Integer rangeEntries = null;
        Integer laterEntries = null;
        if (kind == ParallelSourceKind.TRIAL_BALANCE) {
            TrialBalanceReader.Result result = imports.readTrialBalance(file);
            requireReadable(result.complete(), result.errors());
            vouchers = new ArrayList<>();
            for (TrialBalanceReader.Row row : result.rows()) {
                opening.merge(row.ledgerName(), row.openingMinor(), Math::addExact);
                vouchers.add(rangeTotals(row, last));
            }
        } else {
            SourceReadResult result = imports.read(
                    kind == ParallelSourceKind.TALLY_XML ? ImportKind.TALLY_XML : ImportKind.LEDGER_SHEET, file);
            requireReadable(result.complete(), result.errors());
            for (SourceLedger sourceLedger : result.ledgers()) {
                opening.merge(sourceLedger.name(), sourceLedger.openingBalanceMinor(), Math::addExact);
            }
            vouchers = result.vouchers().stream().filter(voucher -> !voucher.cancelled()).toList();
            rangeEntries = (int) vouchers.stream()
                    .filter(voucher -> !voucher.date().isBefore(run.startsOn()) && !voucher.date().isAfter(last))
                    .count();
            laterEntries = (int) vouchers.stream().filter(voucher -> voucher.date().isAfter(last)).count();
        }

        List<DailyTotal> totals = ledger.ledgerTotals(tenantId, run.startsOn(), last);
        ParallelRunCalculator.Inputs draft = new ParallelRunCalculator.Inputs(
                run.startsOn(), last, opening, accountOf, vouchers, totals, Set.of());
        Set<String> existing = ledger.accountCodes(tenantId, ParallelRunCalculator.accountsToCompare(draft));
        List<Line> lines = ParallelRunCalculator.compare(new ParallelRunCalculator.Inputs(
                run.startsOn(), last, opening, accountOf, vouchers, totals, existing));

        int matched = (int) lines.stream().filter(line -> line.status() == LineStatus.MATCHED).count();
        int mismatched = (int) lines.stream().filter(line -> line.status() == LineStatus.MISMATCHED).count();
        int unverifiable = lines.size() - matched - mismatched;
        ParallelComparison comparison = new ParallelComparison(
                UUID.randomUUID(), runId, runs.nextComparisonNumber(runId), kind,
                mismatched + unverifiable == 0 ? ParallelComparison.Status.CLEAN : ParallelComparison.Status.DIFFERENCES,
                HistoryImportService.sha256(file), file.length, run.startsOn(), last, rangeEntries, laterEntries, today,
                lines.size(), matched, mismatched, unverifiable, actorId, null, true);
        // The totals are read in one statement, so the digest is of exactly what was compared.
        runs.insertComparison(tenantId, comparison, lines, ParallelRunCalculator.ledgerDigest(totals));
        return runs.findComparison(runId, comparison.id()).orElseThrow();
    }

    /**
     * Records the switch-over date. Refused unless the latest comparison is clean and runs through exactly
     * the end date, every committed import's latest verification run is {@code VERIFIED} or
     * {@code ACCEPTED}, and the ledger's totals through that date are still the ones the comparison read.
     */
    @Transactional
    public ParallelRun switchOver(UUID tenantId, UUID actorId, UUID runId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        // The run's lock keeps its end date and its latest comparison as read here.
        ParallelRun run = lockRunning(runId, expectedVersion);
        ParallelRun.LatestComparison latest = run.latestComparison();
        if (latest == null) {
            throw conflict(ProblemCode.CONFLICT, "No comparison yet; switching over needs a clean comparison");
        }
        if (latest.status() != ParallelComparison.Status.CLEAN) {
            throw conflict(ProblemCode.CONFLICT, "The latest comparison (number " + latest.comparisonNumber()
                    + ") has differences; switching over needs a clean comparison");
        }
        // Exactly the end date: differences on two days can cancel out over a longer range, so a clean
        // comparison through a later date says nothing about a run that was shortened since.
        if (!latest.throughDate().equals(run.endsOn())) {
            throw conflict(ProblemCode.CONFLICT, "The latest comparison runs through " + latest.throughDate()
                    + ", not the end date, " + run.endsOn() + "; compare through the end date, or change the end date");
        }

        // An import cannot become COMMITTED, a verification run be published, or a posting dated on or before
        // the end date land until this transaction ends; postings in progress there commit first.
        runs.lockCutover(tenantId);
        periodLock.holdPostingsThrough(tenantId, run.endsOn());

        // [Decided 2026-12-26] The imported history is verified before the old system is left.
        // Every committed import holds dates up to the cut-over date: none may post after it (decision 7).
        Optional<ImportVerificationRepository.UnverifiedJob> unverified =
                verifications.unverifiedCommittedJobs().stream().findFirst();
        if (unverified.isPresent()) {
            ImportVerificationRepository.UnverifiedJob job = unverified.get();
            throw conflict(ProblemCode.CONFLICT, "Import " + job.id() + " is not verified"
                    + (job.latestStatus() == null ? " (it has no verification run)"
                            : " (its latest verification run is " + job.latestStatus() + ")")
                    + "; verify it, or accept its differences with a reason, before switching over");
        }
        // The Societix side as it stands now, under the locks above, against the one the comparison read.
        String now = ParallelRunCalculator.ledgerDigest(ledger.ledgerTotals(tenantId, run.startsOn(), latest.throughDate()));
        if (!now.equals(latest.ledgerDigest())) {
            throw conflict(ProblemCode.CONFLICT, "The ledger has changed through " + latest.throughDate()
                    + " since comparison " + latest.comparisonNumber()
                    + "; compare again before switching over");
        }
        runs.switchOver(runId, calendar.today(tenantId), actorId);
        return runs.find(runId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public ParallelRun run(UUID tenantId, UUID runId) {
        tenantSql.setTenant(tenantId);
        return runs.find(runId).orElseThrow(ParallelRunNotFoundException::new);
    }

    @Transactional(readOnly = true)
    public Page<ParallelRun> runs(UUID tenantId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        int size = Cursors.limit(limit);
        String key = Cursors.decode(cursor);
        Instant beforeStartedAt = null;
        UUID beforeId = null;
        if (key != null) {
            int bar = key.indexOf('|');
            try {
                beforeStartedAt = Instant.parse(key.substring(0, bar));
                beforeId = UUID.fromString(key.substring(bar + 1));
            } catch (DateTimeParseException | IllegalArgumentException | IndexOutOfBoundsException exception) {
                throw Cursors.invalidCursor();
            }
        }
        List<ParallelRun> rows = runs.page(beforeStartedAt, beforeId, size + 1);
        boolean more = rows.size() > size;
        List<ParallelRun> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more
                ? Cursors.encode(items.getLast().startedAt() + "|" + items.getLast().id()) : null);
    }

    @Transactional(readOnly = true)
    public ParallelComparison comparison(UUID tenantId, UUID runId, UUID comparisonId) {
        tenantSql.setTenant(tenantId);
        runs.find(runId).orElseThrow(ParallelRunNotFoundException::new);
        return runs.findComparison(runId, comparisonId).orElseThrow(ParallelRunNotFoundException::new);
    }

    @Transactional(readOnly = true)
    public Page<ParallelComparison> comparisons(UUID tenantId, UUID runId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        runs.find(runId).orElseThrow(ParallelRunNotFoundException::new);
        int size = Cursors.limit(limit);
        List<ParallelComparison> rows = runs.comparisonPage(runId, number(cursor), size + 1);
        boolean more = rows.size() > size;
        List<ParallelComparison> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items),
                more ? Cursors.encode(String.valueOf(items.getLast().comparisonNumber())) : null);
    }

    @Transactional(readOnly = true)
    public Page<ParallelComparisonLine> lines(
            UUID tenantId, UUID runId, UUID comparisonId, LineStatus status, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        runs.find(runId).orElseThrow(ParallelRunNotFoundException::new);
        runs.findComparison(runId, comparisonId).orElseThrow(ParallelRunNotFoundException::new);
        int size = Cursors.limit(limit);
        List<ParallelComparisonLine> rows = runs.linePage(
                comparisonId, status == null ? null : status.name(), number(cursor), size + 1);
        boolean more = rows.size() > size;
        List<ParallelComparisonLine> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(String.valueOf(items.getLast().position())) : null);
    }

    /**
     * The last date an import holds: its last voucher, else the date of its opening journal. A later import
     * that repeats earlier vouchers does not move it back.
     */
    private LocalDate lastImportedDate(UUID tenantId, ImportJob job) {
        if (job.lastDate() != null) {
            return job.lastDate();
        }
        return ledger.postedDate(tenantId, job.kind().sourceType(), HistoryImportService.OPENING_SOURCE_KEY)
                .orElse(job.firstDate());
    }

    /**
     * A trial balance row's debits and credits as one source entry on the last compared day, so the
     * calculator puts them inside the range. It is not a balanced voucher and is never posted.
     */
    private static SourceVoucher rangeTotals(TrialBalanceReader.Row row, LocalDate last) {
        List<SourceVoucherLine> lines = new ArrayList<>();
        if (row.debitMinor() != 0) {
            lines.add(new SourceVoucherLine(row.ledgerName(), row.debitMinor(), 0));
        }
        if (row.creditMinor() != 0) {
            lines.add(new SourceVoucherLine(row.ledgerName(), 0, row.creditMinor()));
        }
        return new SourceVoucher("trial-balance:" + row.ledgerName(), "Trial balance", null, last, null, false, lines);
    }

    private ParallelRun lockRunning(UUID runId, long expectedVersion) {
        ParallelRun run = runs.lock(runId).orElseThrow(ParallelRunNotFoundException::new);
        if (run.version() != expectedVersion) {
            throw new StaleVersionException("parallel run", run.version());
        }
        requireRunning(run);
        return run;
    }

    private static void requireRunning(ParallelRun run) {
        if (run.status() != ParallelRun.Status.RUNNING) {
            throw conflict(ProblemCode.INVALID_TRANSITION,
                    "The parallel run is " + run.status() + "; only a RUNNING run can change or take comparisons");
        }
    }

    private static void requireEndDate(LocalDate startsOn, LocalDate endsOn) {
        if (endsOn == null || endsOn.isBefore(startsOn)) {
            throw invalid("endsOn must be on or after the run's first day, " + startsOn);
        }
    }

    /** A file with read errors is refused whole: a comparison never runs on part of a file. */
    private static void requireReadable(boolean complete, List<ReadError> errors) {
        if (complete && errors.isEmpty()) {
            return;
        }
        ReadError first = errors.isEmpty() ? null : errors.getFirst();
        throw invalid("The file has " + errors.size() + " read error(s) and was not compared"
                + (first == null ? "" : "; the first, at " + first.location() + ": " + first.message()));
    }

    private static Integer number(String cursor) {
        String key = Cursors.decode(cursor);
        try {
            return key == null ? null : Integer.valueOf(key);
        } catch (NumberFormatException exception) {
            throw Cursors.invalidCursor();
        }
    }

    private static ImportConflictException conflict(ProblemCode code, String message) {
        return new ImportConflictException(code, message);
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Invalid parallel run request", detail, "PARALLEL-RUN");
    }
}
