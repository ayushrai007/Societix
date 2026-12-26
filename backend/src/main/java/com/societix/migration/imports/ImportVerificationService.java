package com.societix.migration.imports;

import com.societix.migration.imports.VerificationCalculator.Line;
import com.societix.migration.imports.VerificationCalculator.LineStatus;
import com.societix.migration.source.SourceLedger;
import com.societix.migration.source.SourceReadResult;
import com.societix.migration.source.SourceVoucher;
import com.societix.platform.BadRequestException;
import com.societix.platform.approval.ApprovalConflictException;
import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import com.societix.treasury.posting.HistoryLedgerReads;
import com.societix.treasury.posting.HistoryLedgerReads.ImportedSource;
import com.societix.treasury.posting.HistoryLedgerReads.PeriodEnd;
import com.societix.treasury.posting.PeriodCloseLock;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-202: checks a committed import's history against its source and records the result.
 *
 * <p>The file is not stored (SOC-52), so a run takes the job's file again and checks its SHA-256. It reads
 * the source's opening balances, vouchers and any stated closing balances, maps each source ledger to its
 * account through the job's mapping, and compares them with the ledger at the opening date, every period
 * end inside the import and the last imported date. Every line is stored; the run is {@code VERIFIED} only
 * when every line matched.
 *
 * <p>Publishing a run or an acceptance changes what {@link ImportVerificationCloseGuard} tells a period
 * close, so both take the society's period close lock ({@link PeriodCloseLock}) before they write. Lock
 * order: the import job row, then the period close lock, then the run row. A close step takes the period
 * close lock and then the period row, and its guard only reads, so neither waits for the other in a cycle.
 * A close step that holds the lock first commits against the run that was latest before it; the run
 * published after it is then the latest run and holds every later close of those periods.
 *
 * <p>Accepting a mismatched run needs the sign-offs of the society's {@value VerificationSignOffHandler#SUBJECT_TYPE}
 * approval policy (SOC-114). The requesting treasurer is the round's maker; with the default policy, which has
 * no levels, no round opens and the treasurer's request accepts the run, as before. Otherwise the run is
 * accepted only when the round is approved, in the transaction of the last sign-off, which takes the same
 * locks in the same order as a request: the import job, the period close lock, the run, then the round. A new
 * run closes the previous run's pending round.
 */
@Service
public class ImportVerificationService {

    private final TenantSql tenantSql;
    private final ImportJobRepository jobs;
    private final ImportVerificationRepository runs;
    private final HistoryImportService imports;
    private final HistoryLedgerReads ledger;
    private final BusinessCalendar calendar;
    private final PeriodCloseLock closes;
    private final ApprovalEngine approvals;

    public ImportVerificationService(
            TenantSql tenantSql,
            ImportJobRepository jobs,
            ImportVerificationRepository runs,
            HistoryImportService imports,
            HistoryLedgerReads ledger,
            BusinessCalendar calendar,
            PeriodCloseLock closes,
            ApprovalEngine approvals) {
        this.tenantSql = tenantSql;
        this.jobs = jobs;
        this.runs = runs;
        this.imports = imports;
        this.ledger = ledger;
        this.calendar = calendar;
        this.closes = closes;
        this.approvals = approvals;
    }

    public record Page<T>(List<T> items, String nextCursor) {}

    /** A run with its latest sign-off round and that round's request, when acceptance went through one. */
    record RunView(VerificationRun run, ApprovalRound signOff, ImportVerificationRepository.AcceptanceRequest request) {}

    @Transactional
    public RunView verify(UUID tenantId, UUID actorId, UUID jobId, byte[] file) {
        tenantSql.setTenant(tenantId);
        // The job's lock numbers its runs one at a time.
        ImportJob job = jobs.lock(jobId).orElseThrow(ImportNotFoundException::new);
        if (job.status() != ImportStatus.COMMITTED) {
            throw new ImportConflictException(ProblemCode.INVALID_TRANSITION,
                    "The import is " + job.status() + "; only a COMMITTED import can be verified");
        }
        if (!HistoryImportService.sha256(file).equals(job.fileSha256())) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "The file is not the one this import was committed from (SHA-256 differs)");
        }
        SourceReadResult result = imports.read(job.kind(), file);
        if (!result.complete() || result.hasErrors()) {
            // The committed file read cleanly before; anything else means the reader changed.
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "The file no longer reads without errors, so it cannot be verified");
        }

        Map<String, Long> opening = new HashMap<>();
        Map<String, Long> stated = new HashMap<>();
        boolean anyStated = result.ledgers().stream().anyMatch(ledger -> ledger.closingBalanceMinor() != null);
        for (SourceLedger sourceLedger : result.ledgers()) {
            opening.merge(sourceLedger.name(), sourceLedger.openingBalanceMinor(), Math::addExact);
            if (anyStated) {
                // A ledger record without CLOSINGBALANCE states zero, as a missing OPENINGBALANCE does.
                long closing = sourceLedger.closingBalanceMinor() == null ? 0 : sourceLedger.closingBalanceMinor();
                stated.merge(sourceLedger.name(), closing, Math::addExact);
            }
        }
        List<SourceVoucher> vouchers = result.vouchers().stream().filter(voucher -> !voucher.cancelled()).toList();
        Map<String, String> accountOf = new HashMap<>();
        for (LedgerMapping mapping : jobs.ledgers(jobId)) {
            if (mapping.mapped()) {
                accountOf.put(mapping.sourceName(), mapping.accountCode());
            }
        }

        String sourceType = job.kind().sourceType();
        boolean hasOpening = opening.values().stream().anyMatch(balance -> balance != 0);
        Optional<LocalDate> openingJournalDate = hasOpening
                ? ledger.postedDate(tenantId, sourceType, HistoryImportService.OPENING_SOURCE_KEY)
                : Optional.empty();
        LocalDate openingDate = openingJournalDate.orElse(job.firstDate());
        LocalDate lastDate = job.lastDate() != null ? job.lastDate() : openingDate;
        Set<String> voucherKeys = new HashSet<>();
        vouchers.forEach(voucher -> voucherKeys.add(voucher.sourceKey()));
        ImportedSource source = new ImportedSource(
                sourceType, voucherKeys, hasOpening ? HistoryImportService.OPENING_SOURCE_KEY : null);

        List<Line> lines = List.of();
        if (openingDate != null) {
            List<LocalDate> periodEnds = ledger.periodsEndingBetween(tenantId, openingDate, lastDate).stream()
                    .map(PeriodEnd::endsOn).toList();
            Set<String> postedBy = ledger.accountsPostedBy(tenantId, source);
            VerificationCalculator.Inputs draft = new VerificationCalculator.Inputs(
                    openingDate, lastDate, periodEnds, opening, stated, anyStated, accountOf, vouchers, postedBy,
                    Set.of(), List.of());
            Set<String> accounts = VerificationCalculator.accountsToCompare(draft);
            VerificationCalculator.Inputs inputs = new VerificationCalculator.Inputs(
                    openingDate, lastDate, periodEnds, opening, stated, anyStated, accountOf, vouchers, postedBy,
                    ledger.accountCodes(tenantId, accounts),
                    ledger.dailyTotals(tenantId, accounts, lastDate, source));
            lines = VerificationCalculator.compare(inputs);
        }

        // Taken here, not before the reads, so a long comparison does not hold period closes back.
        closes.holdCloses(tenantId);
        Optional<UUID> previous = runs.latestRunId(jobId);
        int matched = (int) lines.stream().filter(line -> line.status() == LineStatus.MATCHED).count();
        int mismatched = (int) lines.stream().filter(line -> line.status() == LineStatus.MISMATCHED).count();
        int unverifiable = lines.size() - matched - mismatched;
        VerificationRun run = new VerificationRun(
                UUID.randomUUID(), jobId, runs.nextRunNumber(jobId),
                mismatched + unverifiable == 0 ? VerificationRun.Status.VERIFIED : VerificationRun.Status.MISMATCHED,
                0, job.fileSha256(), openingDate, openingDate == null ? null : lastDate, calendar.today(tenantId),
                lines.size(), matched, mismatched, unverifiable, actorId, null, null, null, null, true);
        runs.insert(tenantId, run, lines);
        // The previous run can no longer be accepted, so a sign-off waiting on it ends here.
        previous.ifPresent(earlier -> approvals.close(tenantId, VerificationSignOffHandler.SUBJECT_TYPE, earlier));
        return view(tenantId, runs.find(jobId, run.id()).orElseThrow());
    }

    /**
     * Records a treasurer's reason for accepting the latest run's differences, or, when the society's policy
     * needs other sign-offs, opens the round that collects them. The lines stay as they are: acceptance
     * explains a discrepancy, it never removes one.
     */
    @Transactional
    public RunView accept(
            UUID tenantId, UUID actorId, UUID jobId, UUID runId, long expectedVersion, String reason) {
        tenantSql.setTenant(tenantId);
        if (reason == null || reason.isBlank() || reason.strip().length() > 1000) {
            throw new BadRequestException(
                    "Invalid acceptance", "reason must contain between 1 and 1000 characters", "IMPORT");
        }
        jobs.lock(jobId).orElseThrow(ImportNotFoundException::new);
        closes.holdCloses(tenantId);
        VerificationRun run = runs.lock(jobId, runId).orElseThrow(ImportNotFoundException::new);
        if (run.version() != expectedVersion) {
            throw new StaleVersionException("verification run", run.version());
        }
        if (!run.latest()) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "A later verification run exists; only the latest run can be accepted");
        }
        if (run.status() != VerificationRun.Status.MISMATCHED) {
            throw new ImportConflictException(ProblemCode.INVALID_TRANSITION,
                    "The verification run is " + run.status() + "; only a MISMATCHED run can be accepted");
        }
        String why = reason.strip();
        Optional<ApprovalRound> round = approvals.openIfRequired(
                tenantId, VerificationSignOffHandler.SUBJECT_TYPE, runId, digest(runId, why), null, actorId);
        if (round.isPresent()) {
            runs.insertAcceptanceRequest(tenantId, round.get().id(), runId, actorId, why);
        } else {
            runs.accept(runId, actorId, why);
        }
        return view(tenantId, runs.find(jobId, runId).orElseThrow());
    }

    /**
     * A sign-off decision from the approvals inbox. It takes the request's locks, records the decision, and
     * accepts the run when the decision approves the round, with the requesting treasurer's reason.
     */
    @Transactional
    public void decideAcceptance(
            UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision, String reason) {
        tenantSql.setTenant(tenantId);
        // Called from the approvals inbox, so failures are the engine's 409s rather than the import API's.
        UUID jobId = runs.findById(round.subjectId()).orElseThrow(ImportVerificationService::gone).jobId();
        jobs.lock(jobId).orElseThrow(ImportVerificationService::gone);
        closes.holdCloses(tenantId);
        VerificationRun run = runs.lock(jobId, round.subjectId()).orElseThrow(ImportVerificationService::gone);
        ApprovalRound decided = approvals.record(tenantId, round.id(), deciderId, decision, reason);
        if (decided.status() != ApprovalRoundStatus.APPROVED) {
            return;
        }
        // A newer run closes this round, so these hold; checked again so nothing accepts a stale run.
        if (!run.latest() || run.status() != VerificationRun.Status.MISMATCHED) {
            throw new ApprovalConflictException(
                    "The verification run is no longer the latest MISMATCHED run, so it cannot be accepted");
        }
        ImportVerificationRepository.AcceptanceRequest request = runs.acceptanceRequest(round.id())
                .orElseThrow(() -> new IllegalStateException("A sign-off round has no acceptance request"));
        runs.accept(run.id(), request.requestedBy(), request.reason());
    }

    private static ApprovalConflictException gone() {
        return new ApprovalConflictException("The verification run of this sign-off round is not available");
    }

    private RunView view(UUID tenantId, VerificationRun run) {
        Optional<ApprovalRound> round = approvals.latest(tenantId, VerificationSignOffHandler.SUBJECT_TYPE, run.id());
        return new RunView(run, round.orElse(null),
                round.flatMap(found -> runs.acceptanceRequest(found.id())).orElse(null));
    }

    /** What a sign-off approves: this run's differences, for this reason. A new reason starts again. */
    private static String digest(UUID runId, String reason) {
        return HistoryImportService.sha256((runId + "\n" + reason).getBytes(StandardCharsets.UTF_8));
    }

    @Transactional(readOnly = true)
    public RunView run(UUID tenantId, UUID jobId, UUID runId) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return view(tenantId, runs.find(jobId, runId).orElseThrow(ImportNotFoundException::new));
    }

    @Transactional(readOnly = true)
    public Page<RunView> runs(UUID tenantId, UUID jobId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        int size = Cursors.limit(limit);
        List<VerificationRun> rows = runs.page(jobId, number(cursor), size + 1);
        boolean more = rows.size() > size;
        List<VerificationRun> items = more ? rows.subList(0, size) : rows;
        return new Page<>(items.stream().map(run -> view(tenantId, run)).toList(),
                more ? Cursors.encode(String.valueOf(items.getLast().runNumber())) : null);
    }

    @Transactional(readOnly = true)
    public Page<VerificationLine> lines(
            UUID tenantId, UUID jobId, UUID runId, LineStatus status, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        runs.find(jobId, runId).orElseThrow(ImportNotFoundException::new);
        int size = Cursors.limit(limit);
        List<VerificationLine> rows = runs.linePage(
                runId, status == null ? null : status.name(), number(cursor), size + 1);
        boolean more = rows.size() > size;
        List<VerificationLine> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(String.valueOf(items.getLast().position())) : null);
    }

    private static Integer number(String cursor) {
        String key = Cursors.decode(cursor);
        try {
            return key == null ? null : Integer.valueOf(key);
        } catch (NumberFormatException exception) {
            throw Cursors.invalidCursor();
        }
    }
}
