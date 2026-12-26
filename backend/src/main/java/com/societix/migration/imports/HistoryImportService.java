package com.societix.migration.imports;

import com.societix.migration.source.LedgerSheetReader;
import com.societix.migration.source.ReadLimits;
import com.societix.migration.source.SourceLedger;
import com.societix.migration.source.SourceReadResult;
import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.migration.source.TrialBalanceReader;
import com.societix.platform.BadRequestException;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import com.societix.treasury.posting.HistoryPostings;
import com.societix.treasury.posting.ImportedJournal;
import com.societix.treasury.posting.ImportedJournalConflictException;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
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
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-200 part 2: reads an export into a previewed job, keeps its ledger mapping, and commits it into
 * the ledger. The file itself is not stored (SOC-52, #69), so the commit takes the same file again and
 * checks its SHA-256 against the job.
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
    private final ParallelRunRepository parallelRuns;
    private final ReadLimits limits;

    public HistoryImportService(
            TenantSql tenantSql,
            ImportJobRepository jobs,
            HistoryPostings postings,
            ParallelRunRepository parallelRuns,
            ImportLimits importLimits) {
        this.tenantSql = tenantSql;
        this.jobs = jobs;
        this.postings = postings;
        this.parallelRuns = parallelRuns;
        this.limits = new ReadLimits(
                importLimits.maxFileBytes(), ReadLimits.DEFAULT.maxElements(), ReadLimits.DEFAULT.maxErrors());
    }

    public record Page<T>(List<T> items, String nextCursor) {}

    public record Preview(
            ImportJob job,
            int unmappedRequiredCount,
            Page<LedgerMapping> ledgers,
            Page<ImportJobRepository.ErrorRow> errors) {}

    public record Mapping(String sourceLedger, MappingTarget targetKind, String accountCode, UUID unitId, String billHead) {}

    @Transactional
    public Preview create(UUID tenantId, UUID actorId, ImportKind kind, byte[] file) {
        tenantSql.setTenant(tenantId);
        SourceReadResult result = read(kind, file);
        Map<String, long[]> ledgers = new TreeMap<>();
        for (SourceLedger ledger : result.ledgers()) {
            ledgers.computeIfAbsent(ledger.name(), name -> new long[2])[0] += ledger.openingBalanceMinor();
        }
        int postable = 0;
        int cancelled = 0;
        LocalDate first = null;
        LocalDate last = null;
        for (SourceVoucher voucher : result.vouchers()) {
            if (voucher.cancelled()) {
                cancelled++;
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
                rows.add(new LedgerMapping(name, values[0], Math.toIntExact(values[1]), null, null, null, null)));
        ImportJob job = new ImportJob(
                UUID.randomUUID(), kind, ImportStatus.PREVIEWED, 0, sha256(file), file.length, result.complete(),
                rows.size(), postable, cancelled, result.errors().size(), result.openingBalanceDifferenceMinor(),
                first, last, actorId, null, null, null, null, null);
        jobs.insert(tenantId, job, rows, result.errors());
        return preview(tenantId, job.id(), null, null, null);
    }

    @Transactional(readOnly = true)
    public Preview preview(UUID tenantId, UUID jobId, String ledgerCursor, String errorCursor, Integer limit) {
        tenantSql.setTenant(tenantId);
        ImportJob job = jobs.find(jobId).orElseThrow(ImportNotFoundException::new);
        return new Preview(
                job, jobs.unmappedRequiredCount(jobId), ledgerPage(jobId, ledgerCursor, limit),
                errorPage(jobId, errorCursor, limit));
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
        return preview(tenantId, jobId, null, null, null);
    }

    /**
     * Posts the job: the opening balances as one balanced journal on the opening date, then each voucher
     * as an {@code ORDINARY} transaction on its own date, all in this transaction.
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
                    "Every source ledger with a balance or with vouchers must be mapped before the commit");
        }
        Map<String, String> accountOf = new HashMap<>();
        ledgers.stream().filter(LedgerMapping::mapped).forEach(ledger -> accountOf.put(ledger.sourceName(), ledger.accountCode()));
        if (!postings.activeAccountCodes(tenantId, accountOf.values()).containsAll(new HashSet<>(accountOf.values()))) {
            throw new ImportConflictException(ProblemCode.CONFLICT, "A mapped account is no longer active");
        }

        SourceReadResult result = read(job.kind(), file);
        List<ImportedJournal> journals = journals(job, result, ledgers, accountOf, openingDate);
        // A journal posted before with the same content is skipped by post(), so only new journals need an
        // open period; a known key with different content is still a conflict.
        Set<LocalDate> dates = new HashSet<>();
        try {
            for (ImportedJournal journal : journals) {
                if (!postings.alreadyPosted(tenantId, journal)) {
                    dates.add(journal.date());
                }
            }
        } catch (ImportedJournalConflictException exception) {
            throw new ImportConflictException(ProblemCode.CONFLICT, exception.getMessage());
        }
        // SOC-203: after a parallel run's cut-over date the old system's entries are compared, never imported.
        parallelRuns.lockCutover(tenantId);
        Optional<LocalDate> cutover = parallelRuns.cutoverDate();
        if (cutover.isPresent() && dates.stream().anyMatch(date -> date.isAfter(cutover.get()))) {
            throw new ImportConflictException(ProblemCode.CONFLICT, "The import has entries dated after the cut-over "
                    + "date, " + cutover.get() + "; the parallel run compares the old system's later entries and "
                    + "never imports them");
        }
        Optional<LocalDate> closed = postings.firstDateWithoutOpenPeriod(tenantId, dates);
        if (closed.isPresent()) {
            throw new ImportConflictException(ProblemCode.CONFLICT, "No open accounting period accepts " + closed.get()
                    + "; creating earlier financial years' periods is a later part of SOC-200");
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
        jobs.markCommitted(jobId, actorId, posted, alreadyPosted);
        return preview(tenantId, jobId, null, null, null);
    }

    private List<ImportedJournal> journals(
            ImportJob job,
            SourceReadResult result,
            List<LedgerMapping> ledgers,
            Map<String, String> accountOf,
            LocalDate openingDate) {
        List<ImportedJournal> journals = new ArrayList<>();
        List<ImportedJournal.Line> opening = new ArrayList<>();
        for (LedgerMapping ledger : ledgers) {
            long balance = ledger.openingBalanceMinor();
            if (balance != 0) {
                String account = accountOf.get(ledger.sourceName());
                opening.add(balance > 0
                        ? new ImportedJournal.Line(account, balance, 0)
                        : new ImportedJournal.Line(account, 0, Math.negateExact(balance)));
            }
        }
        if (openingDate != null && job.firstDate() != null && openingDate.isAfter(job.firstDate())) {
            throw invalid("openingDate must not be after the first voucher date, " + job.firstDate());
        }
        if (!opening.isEmpty()) {
            LocalDate date = openingDate != null ? openingDate : job.firstDate();
            if (date == null) {
                throw invalid("openingDate is required when the import has opening balances but no vouchers");
            }
            journals.add(new ImportedJournal(
                    job.kind().sourceType(), OPENING_SOURCE_KEY, date, "Imported opening balances", opening));
        }
        for (SourceVoucher voucher : result.vouchers()) {
            if (voucher.cancelled()) {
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

    /** Reads an old system's trial balance with the import limits (SOC-203 parallel run). */
    TrialBalanceReader.Result readTrialBalance(byte[] file) {
        return isZip(file)
                ? new TrialBalanceReader(limits).readXlsx(new ByteArrayInputStream(file))
                : new TrialBalanceReader(limits).readCsv(new ByteArrayInputStream(file));
    }

    /** An .xlsx is a zip file; anything else is read as CSV. */
    private static boolean isZip(byte[] file) {
        return file.length >= 4 && file[0] == 'P' && file[1] == 'K' && file[2] == 3 && file[3] == 4;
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
