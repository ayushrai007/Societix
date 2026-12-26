package com.societix.migration.imports;

import com.societix.migration.source.LedgerSheetReader;
import com.societix.migration.source.ReadLimits;
import com.societix.migration.source.SourceLedger;
import com.societix.migration.source.SourceReadResult;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.platform.BadRequestException;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import com.societix.treasury.posting.EarlierPeriods;
import com.societix.treasury.posting.EarlierPeriodsConflictException;
import com.societix.treasury.posting.HistoryLedgerReads;
import com.societix.treasury.posting.HistoryLedgerReads.AccountPosition;
import com.societix.treasury.posting.HistoryLedgerReads.PeriodEnd;
import com.societix.treasury.posting.HistoryPostings;
import com.societix.treasury.posting.ImportedJournal;
import com.societix.treasury.posting.ImportedJournalConflictException;
import com.societix.treasury.posting.PeriodRange;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.Month;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-200 parts 2 and 3: reads an export into a previewed job, keeps its ledger mapping, and commits it
 * into the ledger, adding the earlier financial years' periods it needs. The file itself is not stored
 * (SOC-52, #69), so the commit takes the same file again and checks its SHA-256 against the job.
 *
 * <p>Part 3 follows the rules the product owner decided on 2026-12-26: earlier periods in the society's own
 * mode; no commit that would create periods or post entries on or before the end of a {@code CLOSED} period;
 * only the earliest file's opening balances are posted, and a later file's are compared with the ledger
 * ({@link LaterFileOpening}: balance-sheet accounts by balance, income and expense accounts by movement since
 * the year start, the earlier years' surplus through the Profit &amp; Loss ledger); a ledger used by a voucher
 * being posted must be mapped even with a zero balance; year-end closing entries are listed, never posted.
 *
 * <p>The commit runs in one request and one database transaction, not through {@code JobRuns}:
 * {@code JobRuns} claims occurrences of recurring jobs and retries them in the background, while a
 * commit is one reviewer's command whose answer the reviewer waits for. The job's row lock stops two
 * commits at once, and the ledger's idempotency keys stop a second posting.
 */
@Service
public class HistoryImportService {

    static final String OPENING_SOURCE_KEY = "opening";

    private final TenantSql tenantSql;
    private final ImportJobRepository jobs;
    private final HistoryPostings postings;
    private final HistoryLedgerReads ledgerReads;
    private final ReadLimits limits;

    public HistoryImportService(
            TenantSql tenantSql,
            ImportJobRepository jobs,
            HistoryPostings postings,
            HistoryLedgerReads ledgerReads,
            ImportLimits importLimits) {
        this.tenantSql = tenantSql;
        this.jobs = jobs;
        this.postings = postings;
        this.ledgerReads = ledgerReads;
        this.limits = new ReadLimits(
                importLimits.maxFileBytes(), ReadLimits.DEFAULT.maxElements(), ReadLimits.DEFAULT.maxErrors());
    }

    public record Page<T>(List<T> items, String nextCursor) {}

    public record Preview(
            ImportJob job,
            int unmappedRequiredCount,
            Page<LedgerMapping> ledgers,
            Page<ImportJobRepository.ErrorRow> errors,
            Page<SkippedVoucher> skippedVouchers,
            Plan plan) {}

    /**
     * What the commit would do now (or, once committed, what it did).
     *
     * @param earlierYearsNetMinor for a later file, the income and expense accounts' net balance from entries
     *     before its financial year, debit positive; null otherwise
     * @param blockers why the commit would be refused now; empty once committed
     * @param notices what the commit checks that the preview cannot, since it has no file; empty once committed
     */
    public record Plan(
            LocalDate openingDate,
            OpeningTreatment openingTreatment,
            int openingDifferences,
            Page<PlannedPeriod> earlierPeriods,
            Page<OpeningLine> openingComparison,
            Long earlierYearsNetMinor,
            List<String> blockers,
            List<String> notices) {}

    public record Mapping(String sourceLedger, MappingTarget targetKind, String accountCode, UUID unitId, String billHead) {}

    @Transactional
    public Preview create(UUID tenantId, UUID actorId, ImportKind kind, byte[] file, List<PeriodRange> manualPeriods) {
        tenantSql.setTenant(tenantId);
        List<PeriodRange> periods = checkManualPeriods(manualPeriods);
        SourceReadResult result = read(kind, file);
        Map<String, long[]> ledgers = new TreeMap<>();
        Set<String> profitAndLoss = new HashSet<>();
        for (SourceLedger ledger : result.ledgers()) {
            ledgers.computeIfAbsent(ledger.name(), name -> new long[2])[0] += ledger.openingBalanceMinor();
            if (ledger.profitAndLoss()) {
                profitAndLoss.add(ledger.name());
            }
        }
        int postable = 0;
        int cancelled = 0;
        int closing = 0;
        LocalDate first = null;
        LocalDate last = null;
        List<SkippedVoucher> skipped = new ArrayList<>();
        for (SourceVoucher voucher : result.vouchers()) {
            if (!voucher.postable()) {
                SkippedVoucher.Reason reason;
                if (voucher.cancelled()) {
                    cancelled++;
                    reason = SkippedVoucher.Reason.CANCELLED;
                } else {
                    closing++;
                    reason = SkippedVoucher.Reason.YEAR_END_CLOSING;
                }
                if (voucher.date() != null && voucher.sourceKey() != null) {
                    skipped.add(new SkippedVoucher(skipped.size(), reason, voucher.sourceKey(), clip(voucher.type()),
                            clip(voucher.number()), voucher.date()));
                }
                continue;
            }
            postable++;
            first = first == null || voucher.date().isBefore(first) ? voucher.date() : first;
            last = last == null || voucher.date().isAfter(last) ? voucher.date() : last;
            Set<String> used = new LinkedHashSet<>();
            voucher.lines().forEach(line -> used.add(line.ledgerName()));
            used.forEach(name -> ledgers.computeIfAbsent(name, key -> new long[2])[1]++);
        }
        List<LedgerMapping> rows = new ArrayList<>();
        ledgers.forEach((name, values) ->
                rows.add(new LedgerMapping(name, values[0], Math.toIntExact(values[1]), null, null, null, null,
                        profitAndLoss.contains(name))));
        ImportJob job = new ImportJob(
                UUID.randomUUID(), kind, ImportStatus.PREVIEWED, 0, sha256(file), file.length, result.complete(),
                rows.size(), postable, cancelled, result.errors().size(), result.openingBalanceDifferenceMinor(),
                first, last, actorId, null, null, null, null, null, closing, null, null, null);
        jobs.insert(tenantId, job, rows, result.errors(), skipped, periods);
        return preview(tenantId, job.id(), null, null);
    }

    @Transactional(readOnly = true)
    public Preview preview(UUID tenantId, UUID jobId, Integer limit, LocalDate openingDate) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        Planning planning = planning(tenantId, job, openingDate);
        return new Preview(
                job, jobs.unmappedRequiredCount(jobId), ledgerPage(jobId, null, limit), errorPage(jobId, null, limit),
                skippedPage(jobId, null, limit),
                new Plan(planning.openingDate(), planning.treatment(), planning.openingDifferences(),
                        earlierPeriodPage(job, planning, null, limit), page(planning.comparison(), null, limit),
                        planning.earlierYearsNet(), planning.blockers(), planning.notices()));
    }

    @Transactional(readOnly = true)
    public Page<LedgerMapping> ledgers(UUID tenantId, UUID jobId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return ledgerPage(jobId, cursor, limit);
    }

    @Transactional(readOnly = true)
    public Page<ImportJobRepository.ErrorRow> errors(UUID tenantId, UUID jobId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return errorPage(jobId, cursor, limit);
    }

    /** The year-end closing entries and cancelled vouchers the import does not post, in file order. */
    @Transactional(readOnly = true)
    public Page<SkippedVoucher> skippedVouchers(UUID tenantId, UUID jobId, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return skippedPage(jobId, cursor, limit);
    }

    /** Before the commit, the periods it would create now; after it, the periods it created. */
    @Transactional(readOnly = true)
    public Page<PlannedPeriod> earlierPeriods(
            UUID tenantId, UUID jobId, LocalDate openingDate, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        Planning planning = job.status() == ImportStatus.PREVIEWED ? planning(tenantId, job, openingDate) : null;
        return earlierPeriodPage(job, planning, cursor, limit);
    }

    /** A later file's opening balances per account against the ledger on its opening date (rule 3). */
    @Transactional(readOnly = true)
    public Page<OpeningLine> openingComparison(
            UUID tenantId, UUID jobId, LocalDate openingDate, String cursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return page(planning(tenantId, job, openingDate).comparison(), cursor, limit);
    }

    /** Replaces the job's whole mapping: a ledger not listed becomes unmapped. */
    @Transactional
    public Preview map(UUID tenantId, UUID jobId, long expectedVersion, List<Mapping> mappings) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.lock(jobId).orElseThrow(ImportNotFoundException::new);
        requireVersion(job, expectedVersion);
        requirePreviewed(job);
        Set<String> known = new HashSet<>();
        jobs.ledgers(jobId).forEach(ledger -> known.add(ledger.sourceName()));
        Set<String> seen = new HashSet<>();
        Set<String> codes = new HashSet<>();
        for (Mapping mapping : mappings) {
            if (mapping == null || mapping.sourceLedger() == null || !known.contains(mapping.sourceLedger())) {
                throw invalid("Every sourceLedger must be a ledger of this import");
            }
            if (!seen.add(mapping.sourceLedger())) {
                throw invalid("A sourceLedger may be mapped only once");
            }
            if (mapping.targetKind() == null || mapping.accountCode() == null || mapping.accountCode().isBlank()) {
                throw invalid("Every mapping needs a targetKind and an accountCode");
            }
            if ((mapping.targetKind() == MappingTarget.UNIT) != (mapping.unitId() != null)) {
                throw invalid("unitId is required for a UNIT mapping and allowed only there");
            }
            boolean billHead = mapping.billHead() != null && !mapping.billHead().isBlank();
            if ((mapping.targetKind() == MappingTarget.BILL_HEAD) != billHead) {
                throw invalid("billHead is required for a BILL_HEAD mapping and allowed only there");
            }
            if (mapping.unitId() != null && !jobs.unitExists(mapping.unitId())) {
                throw invalid("Every unitId must be a unit of the society");
            }
            codes.add(mapping.accountCode());
        }
        if (!postings.activeAccountCodes(tenantId, codes).containsAll(codes)) {
            throw invalid("Every accountCode must be an active account of the society");
        }
        jobs.clearMappings(jobId);
        for (Mapping mapping : mappings) {
            jobs.map(jobId, mapping.sourceLedger(), mapping.targetKind(), mapping.accountCode(), mapping.unitId(),
                    mapping.billHead() == null || mapping.billHead().isBlank() ? null : mapping.billHead().trim());
        }
        jobs.touch(jobId);
        return preview(tenantId, jobId, null, null);
    }

    /**
     * Posts the job in this transaction: the earlier financial years' periods it needs, then the opening
     * balances as one balanced journal when this is the earliest file of the society's history (a later
     * file's are compared with the ledger instead), then each postable voucher as an {@code ORDINARY}
     * transaction on its own date.
     */
    @Transactional
    public Preview commit(
            UUID tenantId, UUID actorId, UUID jobId, long expectedVersion, byte[] file, LocalDate openingDate) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.lock(jobId).orElseThrow(ImportNotFoundException::new);
        requireVersion(job, expectedVersion);
        requirePreviewed(job);
        if (job.createdBy().equals(actorId)) {
            throw new ImportConflictException(ProblemCode.MAKER_CHECKER,
                    "A financial import is committed by a second reviewer, not by the person who uploaded it");
        }
        if (!sha256(file).equals(job.fileSha256())) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "The file is not the one this import was previewed from (SHA-256 differs)");
        }
        if (!job.complete() || job.errorCount() > 0) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "The import has read errors; fix the export and upload it as a new import");
        }
        if (job.openingBalanceDifferenceMinor() != 0) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "The opening balances do not balance; Societix never adds a balancing line");
        }
        List<LedgerMapping> ledgers = jobs.ledgers(jobId);
        if (ledgers.stream().anyMatch(ledger -> ledger.required() && !ledger.mapped())) {
            throw new ImportConflictException(ProblemCode.CONFLICT,
                    "Every source ledger with a balance or used by a voucher being posted must be mapped before "
                            + "the commit, even when its balance is zero");
        }
        Map<String, String> accountOf = accountOf(ledgers);
        if (!postings.activeAccountCodes(tenantId, accountOf.values()).containsAll(new HashSet<>(accountOf.values()))) {
            throw new ImportConflictException(ProblemCode.CONFLICT, "A mapped account is no longer active");
        }
        if (openingDate != null && job.firstDate() != null && openingDate.isAfter(job.firstDate())) {
            throw invalid("openingDate must not be after the first voucher date, " + job.firstDate());
        }
        if (openingDate == null && job.firstDate() == null && hasOpeningBalances(ledgers)) {
            throw invalid("openingDate is required when the import has opening balances but no vouchers");
        }

        // One commit per society at a time, and no period closes meanwhile.
        postings.lockPeriods(tenantId);
        Planning planning = planning(tenantId, job, ledgers, accountOf, openingDate);
        if (planning.openingProblem() != null) {
            throw new ImportConflictException(ProblemCode.CONFLICT, planning.openingProblem());
        }
        if (planning.surplusProblem() != null) {
            throw new ImportConflictException(ProblemCode.CONFLICT, planning.surplusProblem());
        }
        if (planning.openingDifferences() > 0) {
            throw new ImportConflictException(ProblemCode.CONFLICT, differences(planning));
        }
        if (planning.periods().problem() != null) {
            throw new ImportConflictException(ProblemCode.CONFLICT, planning.periods().problem());
        }
        if (!planning.periods().periods().isEmpty()) {
            Optional<PeriodEnd> closedPeriod = postings.closedPeriodEndingOnOrAfter(tenantId, null);
            if (closedPeriod.isPresent()) {
                throw new ImportConflictException(ProblemCode.CONFLICT,
                        closedBeforeEarlierPeriods(closedPeriod.get(), planning.periods().periods().getFirst().startsOn()));
            }
        }

        SourceReadResult result = read(job.kind(), file);
        List<ImportedJournal> journals = new ArrayList<>();
        if (planning.treatment() == OpeningTreatment.POSTED) {
            openingJournal(job, ledgers, accountOf, planning.openingDate()).ifPresent(journals::add);
        }
        journals.addAll(voucherJournals(job, result, accountOf));

        // A journal posted before with the same content is skipped by post(), so only new journals need an
        // open period and must come after every CLOSED period; a known key with different content is still a
        // conflict.
        TreeSet<LocalDate> dates = new TreeSet<>();
        try {
            for (ImportedJournal journal : journals) {
                if (!postings.alreadyPosted(tenantId, journal)) {
                    dates.add(journal.date());
                }
            }
        } catch (ImportedJournalConflictException exception) {
            throw new ImportConflictException(ProblemCode.CONFLICT, exception.getMessage());
        }
        if (!dates.isEmpty()) {
            LocalDate firstNew = dates.first();
            Optional<PeriodEnd> closedPeriod = postings.closedPeriodEndingOnOrAfter(tenantId, firstNew);
            if (closedPeriod.isPresent()) {
                throw new ImportConflictException(ProblemCode.CONFLICT, closedEntry(closedPeriod.get(), firstNew));
            }
        }

        List<EarlierPeriods.Created> created;
        try {
            created = postings.createEarlierPeriods(
                    tenantId, actorId, jobId, planning.openingDate(), jobs.manualPeriods(jobId));
        } catch (EarlierPeriodsConflictException exception) {
            throw new ImportConflictException(ProblemCode.CONFLICT, exception.getMessage());
        }
        jobs.recordCreatedPeriods(tenantId, jobId, created);

        Optional<LocalDate> closed = postings.firstDateWithoutOpenPeriod(tenantId, dates);
        if (closed.isPresent()) {
            throw new ImportConflictException(ProblemCode.CONFLICT, "No open accounting period accepts " + closed.get()
                    + "; the import adds periods only before the society's earliest period, and never moves an "
                    + "entry to another date");
        }
        int posted = 0;
        int alreadyPosted = 0;
        try {
            for (ImportedJournal journal : journals) {
                if (postings.post(tenantId, actorId, journal) == HistoryPostings.Outcome.POSTED) {
                    posted++;
                } else {
                    alreadyPosted++;
                }
            }
        } catch (ImportedJournalConflictException exception) {
            throw new ImportConflictException(ProblemCode.CONFLICT, exception.getMessage());
        }
        jobs.markCommitted(jobId, actorId, posted, alreadyPosted, planning.treatment(), planning.openingDate(),
                created.size());
        return preview(tenantId, jobId, null, null);
    }

    /** Rule 2: earlier periods would come before the end of a {@code CLOSED} period. */
    static String closedBeforeEarlierPeriods(PeriodEnd closed, LocalDate from) {
        return "The accounting period " + closed.startsOn() + " to " + closed.endsOn() + " (id " + closed.periodId()
                + ") is CLOSED, and the import would add earlier accounting periods from " + from + ", before its "
                + "end. A closed period's balances cannot change, so history before it can no longer be imported";
    }

    /** Rule 2: a new entry would be dated on or before the end of a {@code CLOSED} period. */
    static String closedEntry(PeriodEnd closed, LocalDate date) {
        return "The accounting period " + closed.startsOn() + " to " + closed.endsOn() + " (id " + closed.periodId()
                + ") is CLOSED, and the import would post an entry dated " + date + ", on or before its end. A "
                + "closed period's balances cannot change: entries on or before its end are accepted only when they "
                + "are already in the ledger unchanged";
    }

    /**
     * What the commit would do now: its opening date, how it treats the opening balances, the earlier periods
     * it adds and, for a later file, the comparison with the ledger.
     *
     * @param openingProblem why this file cannot be imported at all, or null
     * @param surplusProblem why a later file's earlier years' surplus cannot be compared, or null
     * @param earlierYearsNet for a later file, the income and expense accounts' net from before its year
     */
    record Planning(
            LocalDate openingDate,
            OpeningTreatment treatment,
            String openingProblem,
            String surplusProblem,
            List<OpeningLine> comparison,
            int openingDifferences,
            Long earlierYearsNet,
            EarlierPeriods periods,
            List<String> blockers,
            List<String> notices) {}

    private Planning planning(UUID tenantId, ImportJob job, LocalDate openingDate) {
        List<LedgerMapping> ledgers = jobs.ledgers(job.id());
        if (job.status() != ImportStatus.PREVIEWED) {
            // After the commit: what it did. The comparison is read again from the ledger as it is now.
            OpeningTreatment treatment = job.openingTreatment() == null ? OpeningTreatment.NONE : job.openingTreatment();
            Comparison comparison = treatment == OpeningTreatment.COMPARED && job.openingDate() != null
                    ? compare(tenantId, ledgers, accountOf(ledgers), job.openingDate()) : Comparison.NONE;
            return new Planning(job.openingDate(), treatment, null, null, comparison.lines(),
                    (int) comparison.lines().stream().filter(line -> !line.matched()).count(),
                    comparison.earlierYearsNet(), new EarlierPeriods(List.of(), null), List.of(), List.of());
        }
        return planning(tenantId, job, ledgers, accountOf(ledgers), openingDate);
    }

    private Planning planning(
            UUID tenantId,
            ImportJob job,
            List<LedgerMapping> ledgers,
            Map<String, String> accountOf,
            LocalDate requestedOpeningDate) {
        List<String> blockers = new ArrayList<>();
        LocalDate date = requestedOpeningDate != null ? requestedOpeningDate : job.firstDate();
        boolean unmapped = ledgers.stream().anyMatch(ledger -> ledger.required() && !ledger.mapped());
        if (!job.complete() || job.errorCount() > 0) {
            blockers.add("The import has read errors");
        }
        if (job.openingBalanceDifferenceMinor() != 0) {
            blockers.add("The opening balances do not balance");
        }
        if (unmapped) {
            blockers.add("A source ledger with a balance or used by a voucher being posted is unmapped");
        }
        if (requestedOpeningDate != null && job.firstDate() != null && requestedOpeningDate.isAfter(job.firstDate())) {
            blockers.add("openingDate must not be after the first voucher date, " + job.firstDate());
            date = job.firstDate();
        }

        String openingProblem = null;
        boolean openingAlreadyPosted = false;
        OpeningTreatment treatment;
        boolean hasOpening = hasOpeningBalances(ledgers);
        List<ImportJob> others = jobs.otherCommitted(job.id());
        LocalDate earliest = others.stream()
                .map(other -> openingDateOf(tenantId, other))
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .orElse(null);
        if (others.isEmpty()) {
            treatment = hasOpening ? OpeningTreatment.POSTED : OpeningTreatment.NONE;
        } else if (date != null && earliest != null && date.isBefore(earliest)) {
            treatment = OpeningTreatment.NONE;
            openingProblem = "An import whose history starts on " + earliest + " is already committed. History is "
                    + "imported oldest file first, so a file that starts earlier cannot be added before it";
        } else if (hasOpening && !unmapped && sameOpeningPosted(tenantId, job, ledgers, accountOf, date)) {
            // The earliest file again: its opening journal is in the ledger with the same date and lines.
            treatment = OpeningTreatment.POSTED;
            openingAlreadyPosted = true;
        } else if (job.kind() == ImportKind.LEDGER_SHEET || date == null) {
            // A sheet states no opening balances; a file with no date has nothing to compare on.
            treatment = OpeningTreatment.NONE;
        } else {
            treatment = OpeningTreatment.COMPARED;
        }
        if (openingProblem != null) {
            blockers.add(openingProblem);
        }

        Comparison comparison = treatment == OpeningTreatment.COMPARED && date != null && !unmapped
                ? compare(tenantId, ledgers, accountOf, date) : Comparison.NONE;
        if (comparison.surplusProblem() != null) {
            blockers.add(comparison.surplusProblem());
        }
        int differences = (int) comparison.lines().stream().filter(line -> !line.matched()).count();
        EarlierPeriods periods = openingProblem != null
                ? new EarlierPeriods(List.of(), null)
                : postings.planEarlierPeriods(tenantId, date, jobs.manualPeriods(job.id()));
        List<String> notices = new ArrayList<>();
        Planning planning = new Planning(date, treatment, openingProblem, comparison.surplusProblem(),
                comparison.lines(), differences, comparison.earlierYearsNet(), periods, blockers, notices);
        if (differences > 0) {
            blockers.add(differences(planning));
        }
        if (periods.problem() != null) {
            blockers.add(periods.problem());
        }

        // Rule 2: nothing new on or before the end of a CLOSED period. The periods and the opening journal are
        // known here; which vouchers are already in the ledger only the commit can tell, with the file.
        if (!periods.periods().isEmpty()) {
            postings.closedPeriodEndingOnOrAfter(tenantId, null).ifPresent(closed ->
                    blockers.add(closedBeforeEarlierPeriods(closed, periods.periods().getFirst().startsOn())));
        }
        LocalDate openingOn = date;
        if (treatment == OpeningTreatment.POSTED && hasOpening && !openingAlreadyPosted && openingOn != null) {
            postings.closedPeriodEndingOnOrAfter(tenantId, openingOn).ifPresent(closed ->
                    blockers.add(closedEntry(closed, openingOn)));
        }
        if (job.firstDate() != null) {
            postings.closedPeriodEndingOnOrAfter(tenantId, job.firstDate()).ifPresent(closed -> notices.add(
                    "Vouchers dated from " + job.firstDate() + " to " + closed.endsOn() + " fall on or before the "
                            + "end of the CLOSED accounting period " + closed.startsOn() + " to " + closed.endsOn()
                            + ". The commit accepts each of them only if it is already in the ledger unchanged (an "
                            + "overlapping export), and is refused otherwise"));
        }
        return planning;
    }

    /**
     * Where an import's history starts: the date its commit recorded, else (a job committed before V59) its
     * opening journal's date, else its first voucher date.
     */
    LocalDate openingDateOf(UUID tenantId, ImportJob job) {
        if (job.openingDate() != null || job.openingTreatment() != null) {
            return job.openingDate() != null ? job.openingDate() : job.firstDate();
        }
        boolean hasOpening = jobs.ledgers(job.id()).stream().anyMatch(ledger -> ledger.openingBalanceMinor() != 0);
        if (hasOpening) {
            Optional<LocalDate> posted = ledgerReads.postedDate(tenantId, job.kind().sourceType(), OPENING_SOURCE_KEY);
            if (posted.isPresent()) {
                return posted.get();
            }
        }
        return job.firstDate();
    }

    /** Whether the import's own opening journal is posted: it posted it, or (before V59) it had balances. */
    boolean postedOpeningJournal(ImportJob job) {
        if (job.openingTreatment() != null) {
            return job.openingTreatment() == OpeningTreatment.POSTED;
        }
        return jobs.ledgers(job.id()).stream().anyMatch(ledger -> ledger.openingBalanceMinor() != 0);
    }

    private boolean sameOpeningPosted(
            UUID tenantId, ImportJob job, List<LedgerMapping> ledgers, Map<String, String> accountOf, LocalDate date) {
        if (date == null) {
            return false;
        }
        Optional<ImportedJournal> opening = openingJournal(job, ledgers, accountOf, date);
        return opening.isPresent() && postings.postedWithSameContent(tenantId, opening.get());
    }

    /**
     * A later file's opening comparison (rule 3, {@link LaterFileOpening}).
     *
     * @param surplusProblem why the earlier years' surplus cannot be compared, or null
     */
    record Comparison(List<OpeningLine> lines, Long earlierYearsNet, String surplusProblem) {
        static final Comparison NONE = new Comparison(List.of(), null, null);
    }

    /**
     * Per account: the file's opening balances, summed through the mapping, against the ledger on the opening
     * date, by the account's basis. Every account with either amount gets a line, so nothing is hidden.
     */
    private Comparison compare(
            UUID tenantId, List<LedgerMapping> ledgers, Map<String, String> accountOf, LocalDate date) {
        Map<String, Long> source = new TreeMap<>();
        for (LedgerMapping ledger : ledgers) {
            String account = accountOf.get(ledger.sourceName());
            if (account != null) {
                source.merge(account, ledger.openingBalanceMinor(), Math::addExact);
            }
        }
        LocalDate yearStart = financialYearStart(date);
        List<AccountPosition> positions = ledgerReads.accountPositions(tenantId, date, yearStart);
        long earlierNet = LaterFileOpening.earlierYearsNet(positions);
        Surplus surplus = surplusAccount(ledgers, positions, earlierNet, yearStart);
        return new Comparison(LaterFileOpening.compare(source, positions, surplus.account()), earlierNet,
                surplus.problem());
    }

    /** The account the file's Profit & Loss ledger is mapped to, or why there is none to compare with. */
    record Surplus(String account, String problem) {}

    /**
     * The surplus account of a later file: the one {@code EQUITY} account that its Profit &amp; Loss ledgers are
     * mapped to. Without one, an earlier years' net of zero needs nothing; any other is a problem.
     */
    static Surplus surplusAccount(
            List<LedgerMapping> ledgers, List<AccountPosition> positions, long earlierNet, LocalDate yearStart) {
        List<LedgerMapping> profitAndLoss = ledgers.stream().filter(LedgerMapping::profitAndLoss).toList();
        Set<String> accounts = new TreeSet<>();
        profitAndLoss.stream().filter(LedgerMapping::mapped).forEach(ledger -> accounts.add(ledger.accountCode()));
        if (accounts.size() > 1) {
            return new Surplus(null, "The file's Profit & Loss ledgers are mapped to more than one account " + accounts
                    + "; map them to the society's one surplus account, so that the earlier years' surplus can be "
                    + "compared");
        }
        if (accounts.size() == 1) {
            String account = accounts.iterator().next();
            String type = positions.stream().filter(position -> position.accountCode().equals(account))
                    .map(AccountPosition::type).findFirst().orElse(null);
            if (!"EQUITY".equals(type)) {
                return new Surplus(null, "The file's Profit & Loss ledger is mapped to " + account + ", which is "
                        + (type == null ? "not an account of the society" : "a " + type + " account")
                        + "; map it to the society's surplus account, an EQUITY account, so that the earlier "
                        + "years' surplus can be compared");
            }
            return new Surplus(account, null);
        }
        if (earlierNet == 0) {
            return new Surplus(null, null);
        }
        String amount = "a net " + (earlierNet < 0 ? "surplus" : "deficit") + " of " + Math.abs(earlierNet)
                + " paise in its income and expense accounts from before " + yearStart;
        if (profitAndLoss.isEmpty()) {
            return new Surplus(null, "The ledger holds " + amount + ", which a later file carries in its Profit & "
                    + "Loss ledger, but no ledger of the file is recognised as one (Tally's reserved Profit & Loss "
                    + "A/c, or a ledger named Profit & Loss or Income & Expenditure), so it cannot be compared");
        }
        return new Surplus(null, "The ledger holds " + amount + "; map the file's Profit & Loss ledger \""
                + profitAndLoss.getFirst().sourceName() + "\" to the society's surplus account (an EQUITY account), "
                + "so that it can be compared with that ledger's opening balance");
    }

    private static String differences(Planning planning) {
        List<OpeningLine> differing = planning.comparison().stream().filter(line -> !line.matched()).toList();
        StringBuilder text = new StringBuilder("The file's opening balances differ from the ledger on "
                + planning.openingDate() + " for " + differing.size() + " account(s)");
        differing.stream().limit(5).forEach(line -> text.append("; ").append(line.accountCode())
                .append(": file ").append(line.sourceBalanceMinor()).append(", ledger ")
                .append(line.ledgerBalanceMinor()).append(", difference ").append(line.differenceMinor()));
        return text.append(" (paise, debit positive; balance-sheet accounts by balance, income and expense accounts "
                + "by movement since ").append(financialYearStart(planning.openingDate()))
                .append(", the surplus account with the earlier years' net). Only the earliest file's opening "
                        + "balances are posted").toString();
    }

    private static boolean hasOpeningBalances(List<LedgerMapping> ledgers) {
        return ledgers.stream().anyMatch(ledger -> ledger.openingBalanceMinor() != 0);
    }

    private static Map<String, String> accountOf(List<LedgerMapping> ledgers) {
        Map<String, String> accountOf = new HashMap<>();
        ledgers.stream().filter(LedgerMapping::mapped)
                .forEach(ledger -> accountOf.put(ledger.sourceName(), ledger.accountCode()));
        return accountOf;
    }

    /** The opening balances as one balanced journal on the opening date, or empty when there are none. */
    private static Optional<ImportedJournal> openingJournal(
            ImportJob job, List<LedgerMapping> ledgers, Map<String, String> accountOf, LocalDate date) {
        List<ImportedJournal.Line> opening = new ArrayList<>();
        for (LedgerMapping ledger : ledgers) {
            long balance = ledger.openingBalanceMinor();
            if (balance != 0) {
                String account = Objects.requireNonNull(accountOf.get(ledger.sourceName()));
                opening.add(balance > 0
                        ? new ImportedJournal.Line(account, balance, 0)
                        : new ImportedJournal.Line(account, 0, Math.negateExact(balance)));
            }
        }
        if (opening.isEmpty() || date == null) {
            return Optional.empty();
        }
        return Optional.of(new ImportedJournal(
                job.kind().sourceType(), OPENING_SOURCE_KEY, date, "Imported opening balances", opening));
    }

    /** Every postable voucher: cancelled vouchers and year-end closing entries are left out. */
    private static List<ImportedJournal> voucherJournals(
            ImportJob job, SourceReadResult result, Map<String, String> accountOf) {
        List<ImportedJournal> journals = new ArrayList<>();
        for (SourceVoucher voucher : result.vouchers()) {
            if (!voucher.postable()) {
                continue;
            }
            List<ImportedJournal.Line> lines = new ArrayList<>();
            for (SourceVoucherLine line : voucher.lines()) {
                if (line.debitMinor() == 0 && line.creditMinor() == 0) {
                    continue;
                }
                String account = Objects.requireNonNull(accountOf.get(line.ledgerName()));
                lines.add(new ImportedJournal.Line(account, line.debitMinor(), line.creditMinor()));
            }
            if (lines.size() < 2) {
                continue;
            }
            journals.add(new ImportedJournal(
                    job.kind().sourceType(), voucher.sourceKey(), voucher.date(), description(voucher), lines));
        }
        return journals;
    }

    /** Shape only; whether the ranges cover the society's manual years is checked at preview and commit. */
    private static List<PeriodRange> checkManualPeriods(List<PeriodRange> ranges) {
        if (ranges == null || ranges.isEmpty()) {
            return List.of();
        }
        if (ranges.size() > MAX_MANUAL_PERIODS) {
            throw invalid("At most " + MAX_MANUAL_PERIODS + " manual periods can be listed");
        }
        LocalDate previousEnd = null;
        for (PeriodRange range : ranges) {
            if (range == null || range.startsOn() == null || range.endsOn() == null) {
                throw invalid("Every manual period needs a startsOn and an endsOn");
            }
            if (range.endsOn().isBefore(range.startsOn())
                    || !financialYearStart(range.startsOn()).equals(financialYearStart(range.endsOn()))) {
                throw invalid("A manual period must end on or after its start and stay inside one financial year");
            }
            if (previousEnd != null && !range.startsOn().isAfter(previousEnd)) {
                throw invalid("Manual periods must be listed in date order without overlapping");
            }
            previousEnd = range.endsOn();
        }
        return List.copyOf(ranges);
    }

    static final int MAX_MANUAL_PERIODS = 600;

    private static String clip(String text) {
        return text == null || text.length() <= 200 ? text : text.substring(0, 200);
    }

    /** Type and number only: narration may hold residents' personal data and is not posted. */
    private static String description(SourceVoucher voucher) {
        String text = "Imported " + (voucher.type() == null ? "voucher" : voucher.type())
                + (voucher.number() == null ? "" : " " + voucher.number());
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    /** Reads the file with the import limits; verification (SOC-202) reads the same file again. */
    SourceReadResult read(ImportKind kind, byte[] file) {
        return switch (kind) {
            case TALLY_XML -> new com.societix.migration.source.TallyXmlReader(limits)
                    .read(new ByteArrayInputStream(file));
            case LEDGER_SHEET -> isZip(file)
                    ? new LedgerSheetReader(limits).readXlsx(new ByteArrayInputStream(file))
                    : new LedgerSheetReader(limits).readCsv(new ByteArrayInputStream(file));
        };
    }

    /** An .xlsx is a zip file; anything else is read as CSV. */
    private static boolean isZip(byte[] file) {
        return file.length >= 4 && file[0] == 'P' && file[1] == 'K' && file[2] == 3 && file[3] == 4;
    }

    private Page<SkippedVoucher> skippedPage(UUID jobId, String cursor, Integer limit) {
        int size = Cursors.limit(limit);
        List<SkippedVoucher> rows = jobs.skippedPage(jobId, position(cursor), size + 1);
        boolean more = rows.size() > size;
        List<SkippedVoucher> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(String.valueOf(items.getLast().position())) : null);
    }

    /** Planned periods before the commit, created ones after it; keyed by start date. */
    private Page<PlannedPeriod> earlierPeriodPage(ImportJob job, Planning planning, String cursor, Integer limit) {
        int size = Cursors.limit(limit);
        LocalDate after = date(cursor);
        List<PlannedPeriod> rows;
        if (job.status() == ImportStatus.PREVIEWED) {
            rows = planning.periods().periods().stream()
                    .filter(period -> after == null || period.startsOn().isAfter(after))
                    .limit(size + 1L)
                    .map(period -> new PlannedPeriod(period.startsOn(), period.endsOn(), period.mode(), null))
                    .toList();
        } else {
            rows = jobs.createdPeriodPage(job.id(), after, size + 1);
        }
        boolean more = rows.size() > size;
        List<PlannedPeriod> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(items.getLast().startsOn().toString()) : null);
    }

    /** Comparison lines keyed by account code, in byte order. */
    private static Page<OpeningLine> page(List<OpeningLine> lines, String cursor, Integer limit) {
        int size = Cursors.limit(limit);
        String after = Cursors.decode(cursor);
        List<OpeningLine> rows = lines.stream()
                .filter(line -> after == null || line.accountCode().compareTo(after) > 0)
                .limit(size + 1L)
                .toList();
        boolean more = rows.size() > size;
        List<OpeningLine> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(items.getLast().accountCode()) : null);
    }

    private static Integer position(String cursor) {
        String key = Cursors.decode(cursor);
        try {
            return key == null ? null : Integer.valueOf(key);
        } catch (NumberFormatException exception) {
            throw Cursors.invalidCursor();
        }
    }

    private static LocalDate date(String cursor) {
        String key = Cursors.decode(cursor);
        try {
            return key == null ? null : LocalDate.parse(key);
        } catch (java.time.format.DateTimeParseException exception) {
            throw Cursors.invalidCursor();
        }
    }

    /** The 1 April that starts the Indian financial year holding {@code date}. */
    static LocalDate financialYearStart(LocalDate date) {
        int year = date.getMonthValue() < Month.APRIL.getValue() ? date.getYear() - 1 : date.getYear();
        return LocalDate.of(year, Month.APRIL, 1);
    }

    private Page<LedgerMapping> ledgerPage(UUID jobId, String cursor, Integer limit) {
        int size = Cursors.limit(limit);
        List<LedgerMapping> rows = jobs.ledgerPage(jobId, Cursors.decode(cursor), size + 1);
        boolean more = rows.size() > size;
        List<LedgerMapping> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(items.getLast().sourceName()) : null);
    }

    private Page<ImportJobRepository.ErrorRow> errorPage(UUID jobId, String cursor, Integer limit) {
        int size = Cursors.limit(limit);
        String key = Cursors.decode(cursor);
        Integer after;
        try {
            after = key == null ? null : Integer.valueOf(key);
        } catch (NumberFormatException exception) {
            throw Cursors.invalidCursor();
        }
        List<ImportJobRepository.ErrorRow> rows = jobs.errorPage(jobId, after, size + 1);
        boolean more = rows.size() > size;
        List<ImportJobRepository.ErrorRow> items = more ? rows.subList(0, size) : rows;
        return new Page<>(List.copyOf(items), more ? Cursors.encode(String.valueOf(items.getLast().position())) : null);
    }

    private static void requireVersion(ImportJob job, long expectedVersion) {
        if (job.version() != expectedVersion) {
            throw new StaleVersionException("import job", job.version());
        }
    }

    private static void requirePreviewed(ImportJob job) {
        if (job.status() != ImportStatus.PREVIEWED) {
            throw new ImportConflictException(ProblemCode.INVALID_TRANSITION,
                    "The import is " + job.status() + "; only a PREVIEWED import can be mapped or committed");
        }
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Invalid import request", detail, "IMPORT");
    }

    static String sha256(byte[] file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
