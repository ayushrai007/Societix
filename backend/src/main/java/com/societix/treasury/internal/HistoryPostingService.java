package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.data.AccountingPeriodRepository.Event;
import com.societix.treasury.data.LedgerAdjustmentRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EarlierPeriodPlanner;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PeriodOrigin;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.posting.EarlierPeriods;
import com.societix.treasury.posting.EarlierPeriodsConflictException;
import com.societix.treasury.posting.HistoryLedgerReads;
import com.societix.treasury.posting.HistoryPostings;
import com.societix.treasury.posting.ImportedJournal;
import com.societix.treasury.posting.ImportedJournalConflictException;
import com.societix.treasury.posting.PeriodRange;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts imported journals as {@code ORDINARY} transactions on their own dates (SOC-200). A journal goes
 * only into the {@code OPEN} period that covers its date; it is never redirected to the current period.
 *
 * <p>It also adds the earlier financial years' periods an import needs (SOC-200 part 3, decided
 * 2026-12-26), the one path that may add periods before the society's earliest one (the exception to R8.2).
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
    private final AccountingPeriodRepository periodRows;
    private final LedgerAdjustmentRepository accounts;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public HistoryPostingService(
            TenantSql tenantSql,
            JdbcTemplate jdbc,
            AccountingPeriodService periods,
            AccountingPeriodRepository periodRows,
            LedgerAdjustmentRepository accounts,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.jdbc = jdbc;
        this.periods = periods;
        this.periodRows = periodRows;
        this.accounts = accounts;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockPeriods(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        periodRows.lockSociety(tenantId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<HistoryLedgerReads.PeriodEnd> closedPeriodEndingOnOrAfter(UUID tenantId, LocalDate date) {
        tenantSql.setTenant(tenantId);
        return periodRows.findFirstClosedEndingOnOrAfter(date).map(period -> new HistoryLedgerReads.PeriodEnd(
                period.id(), period.startsOn(), period.endsOn(), period.status().name()));
    }

    static final String CLOSING_PERIOD = "An accounting period is CLOSING; finish or reject that close before the "
            + "import adds earlier periods, so that periods still close in date order";

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public EarlierPeriods planEarlierPeriods(UUID tenantId, LocalDate firstDate, List<PeriodRange> manualRanges) {
        tenantSql.setTenant(tenantId);
        LocalDate earliest = periodRows.findEarliest().map(AccountingPeriod::startsOn).orElse(null);
        EarlierPeriods plan = EarlierPeriodPlanner.plan(
                firstDate, earliest, year -> periodRows.modeFor(tenantId, year), List.copyOf(manualRanges));
        if (!plan.periods().isEmpty() && periodRows.hasClosing()) {
            // An earlier OPEN period would let that close be confirmed out of date order.
            return new EarlierPeriods(List.of(), CLOSING_PERIOD);
        }
        return plan;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<EarlierPeriods.Created> createEarlierPeriods(
            UUID tenantId, UUID actorId, UUID importId, LocalDate firstDate, List<PeriodRange> manualRanges) {
        lockPeriods(tenantId);
        EarlierPeriods plan = planEarlierPeriods(tenantId, firstDate, manualRanges);
        if (plan.problem() != null) {
            throw new EarlierPeriodsConflictException(plan.problem());
        }
        if (!plan.periods().isEmpty()) {
            Optional<HistoryLedgerReads.PeriodEnd> closed = closedPeriodEndingOnOrAfter(tenantId, null);
            if (closed.isPresent()) {
                // The import checks this first and explains it; this keeps the rule for any other caller.
                throw new EarlierPeriodsConflictException("The accounting period " + closed.get().startsOn() + " to "
                        + closed.get().endsOn() + " is CLOSED, so no earlier period can be added before it");
            }
        }

        String reason = "Created by history import " + importId;
        List<EarlierPeriods.Created> created = new ArrayList<>();
        Map<LocalDate, ObjectNode> years = new LinkedHashMap<>();
        for (EarlierPeriods.Planned period : plan.periods()) {
            PeriodOrigin origin = AccountingPeriodMode.valueOf(period.mode()) == AccountingPeriodMode.MANUAL
                    ? PeriodOrigin.MANUAL : PeriodOrigin.GENERATED;
            LocalDate year = AccountingCalendar.financialYearStart(period.startsOn());
            long id = periodRows.insert(tenantId, period.startsOn(), period.endsOn(), origin);
            periodRows.appendEvent(tenantId, new Event("PERIOD_CREATED", actorId, id, null, year, null, "OPEN", reason));
            ObjectNode payload = years.computeIfAbsent(year, start -> {
                ObjectNode node = jsonMapper.createObjectNode()
                        .put("financialYearStart", start.toString())
                        .put("origin", origin.name())
                        .put("importJobId", importId.toString());
                node.putArray("periods");
                return node;
            });
            ((ArrayNode) payload.get("periods")).addObject()
                    .put("periodId", id)
                    .put("startsOn", period.startsOn().toString())
                    .put("endsOn", period.endsOn().toString());
            created.add(new EarlierPeriods.Created(id, period.startsOn(), period.endsOn(), period.mode()));
        }
        years.values().forEach(payload -> outbox.append(new OutboxEvent(tenantId, "treasury.period.created", payload)));
        return created;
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

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public boolean postedWithSameContent(UUID tenantId, ImportedJournal journal) {
        tenantSql.setTenant(tenantId);
        return posted(journal.idempotencyKey(), journal) == Posted.SAME;
    }

    private enum Posted { ABSENT, SAME, DIFFERENT }

    /** True when the key was posted with the same date and lines; a different content is a conflict. */
    private boolean alreadyPosted(String key, ImportedJournal journal) {
        return switch (posted(key, journal)) {
            case ABSENT -> false;
            case SAME -> true;
            case DIFFERENT -> throw new ImportedJournalConflictException(
                    "The source key " + journal.sourceKey() + " was posted before with different content");
        };
    }

    private Posted posted(String key, ImportedJournal journal) {
        List<UUID> found = jdbc.query(
                "SELECT id FROM ledger_transaction WHERE idempotency_key = ?",
                (row, number) -> row.getObject("id", UUID.class),
                key);
        if (found.isEmpty()) {
            return Posted.ABSENT;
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
        return journal.date().equals(date) && sortedPosted.equals(sortedNew) ? Posted.SAME : Posted.DIFFERENT;
    }
}
