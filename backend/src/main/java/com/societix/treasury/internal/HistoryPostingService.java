package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.LedgerAdjustmentRepository;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.posting.HistoryPostings;
import com.societix.treasury.posting.ImportedJournal;
import com.societix.treasury.posting.ImportedJournalConflictException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts imported journals as {@code ORDINARY} transactions on their own dates (SOC-200). A journal goes
 * only into the {@code OPEN} period that covers its date; it is never redirected to the current period.
 */
@Service
public class HistoryPostingService implements HistoryPostings {

    private static final Comparator<ImportedJournal.Line> LINE_ORDER = Comparator
            .comparing(ImportedJournal.Line::accountCode)
            .thenComparingLong(ImportedJournal.Line::debitMinor)
            .thenComparingLong(ImportedJournal.Line::creditMinor);

    private final TenantSql tenantSql;
    private final JdbcTemplate jdbc;
    private final AccountingPeriodService periods;
    private final LedgerAdjustmentRepository accounts;

    public HistoryPostingService(
            TenantSql tenantSql,
            JdbcTemplate jdbc,
            AccountingPeriodService periods,
            LedgerAdjustmentRepository accounts) {
        this.tenantSql = tenantSql;
        this.jdbc = jdbc;
        this.periods = periods;
        this.accounts = accounts;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Set<String> activeAccountCodes(UUID tenantId, Collection<String> codes) {
        tenantSql.setTenant(tenantId);
        return Set.copyOf(accounts.findActiveAccounts(codes).keySet());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<LocalDate> firstDateWithoutOpenPeriod(UUID tenantId, Collection<LocalDate> dates) {
        for (LocalDate date : new TreeSet<>(dates)) {
            try {
                periods.resolveForPosting(tenantId, date, EntryKind.ORDINARY, PostingSource.USER);
            } catch (AccountingPeriodConflictException exception) {
                return Optional.of(date);
            }
        }
        return Optional.empty();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean alreadyPosted(UUID tenantId, ImportedJournal journal) {
        tenantSql.setTenant(tenantId);
        return alreadyPosted(journal.idempotencyKey(), journal);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome post(UUID tenantId, UUID postedBy, ImportedJournal journal) {
        tenantSql.setTenant(tenantId);
        String key = journal.idempotencyKey();
        if (alreadyPosted(key, journal)) {
            return Outcome.ALREADY_POSTED;
        }
        Set<String> codes = journal.lines().stream().map(ImportedJournal.Line::accountCode).collect(Collectors.toSet());
        Map<String, Long> ids = accounts.findActiveAccounts(codes);
        if (!ids.keySet().containsAll(codes)) {
            throw new ImportedJournalConflictException("A mapped account is not an active account of the society");
        }
        PostingPeriod period;
        try {
            period = periods.resolveForPosting(tenantId, journal.date(), EntryKind.ORDINARY, PostingSource.USER);
        } catch (AccountingPeriodConflictException exception) {
            throw new ImportedJournalConflictException("No open accounting period accepts " + journal.date());
        }
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update(
                """
                INSERT INTO ledger_transaction(id, tenant_id, txn_date, description, source_type, source_ref,
                    idempotency_key, period_id, posted_by, entry_kind)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ORDINARY')
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                """,
                id,
                tenantId,
                period.postingDate(),
                journal.description(),
                journal.sourceType(),
                journal.sourceKey(),
                key,
                period.periodId(),
                postedBy.toString());
        if (inserted == 0) {
            // A concurrent import posted the same key first.
            if (alreadyPosted(key, journal)) {
                return Outcome.ALREADY_POSTED;
            }
            throw new ImportedJournalConflictException("The source key " + journal.sourceKey() + " was posted already");
        }
        for (ImportedJournal.Line line : journal.lines()) {
            jdbc.update(
                    "INSERT INTO ledger_entry(tenant_id, txn_id, account_id, debit_minor, credit_minor) VALUES (?, ?, ?, ?, ?)",
                    tenantId,
                    id,
                    ids.get(line.accountCode()),
                    line.debitMinor(),
                    line.creditMinor());
        }
        return Outcome.POSTED;
    }

    /** True when the key was posted with the same date and lines; a different content is a conflict. */
    private boolean alreadyPosted(String key, ImportedJournal journal) {
        List<UUID> found = jdbc.query(
                "SELECT id FROM ledger_transaction WHERE idempotency_key = ?",
                (row, number) -> row.getObject("id", UUID.class),
                key);
        if (found.isEmpty()) {
            return false;
        }
        UUID id = found.getFirst();
        LocalDate date = jdbc.queryForObject(
                "SELECT txn_date FROM ledger_transaction WHERE id = ?", LocalDate.class, id);
        List<ImportedJournal.Line> posted = jdbc.query(
                """
                SELECT account.code, entry.debit_minor, entry.credit_minor
                FROM ledger_entry entry
                JOIN ledger_account account ON account.tenant_id = entry.tenant_id AND account.id = entry.account_id
                WHERE entry.txn_id = ?
                """,
                (row, number) -> new ImportedJournal.Line(
                        row.getString("code"), row.getLong("debit_minor"), row.getLong("credit_minor")),
                id);
        List<ImportedJournal.Line> sortedPosted = posted.stream().sorted(LINE_ORDER).toList();
        List<ImportedJournal.Line> sortedNew = journal.lines().stream().sorted(LINE_ORDER).toList();
        if (journal.date().equals(date) && sortedPosted.equals(sortedNew)) {
            return true;
        }
        throw new ImportedJournalConflictException(
                "The source key " + journal.sourceKey() + " was posted before with different content");
    }
}
