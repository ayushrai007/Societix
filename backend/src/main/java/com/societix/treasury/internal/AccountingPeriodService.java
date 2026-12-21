package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodPolicy;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PeriodStatus;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Reads a society's accounting periods and decides which period a posting belongs to. */
@Service
public class AccountingPeriodService {

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository periods;
    private final Clock clock;

    @Autowired
    public AccountingPeriodService(TenantSql tenantSql, AccountingPeriodRepository periods) {
        this(tenantSql, periods, Clock.systemUTC());
    }

    public AccountingPeriodService(TenantSql tenantSql, AccountingPeriodRepository periods, Clock clock) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.clock = clock;
    }

    /** One keyset page in date order. The extra row only tells whether another page exists. */
    public record Page(List<AccountingPeriod> items, LocalDate nextCursor) {}

    @Transactional(readOnly = true)
    public Page list(UUID tenantId, AccountingPeriodRepository.Filter filter, LocalDate cursor, int limit) {
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new AccountingPeriodRequestException("from must be on or before to");
        }
        tenantSql.setTenant(tenantId);
        List<AccountingPeriod> found = periods.findPage(filter, cursor, limit + 1);
        if (found.size() <= limit) {
            return new Page(found, null);
        }
        List<AccountingPeriod> items = List.copyOf(found.subList(0, limit));
        return new Page(items, items.getLast().startsOn());
    }

    @Transactional(readOnly = true)
    public AccountingPeriod get(UUID tenantId, long periodId) {
        tenantSql.setTenant(tenantId);
        return periods.findById(periodId)
                .orElseThrow(() -> new AccountingPeriodNotFoundException("Accounting period was not found"));
    }

    @Transactional(readOnly = true)
    public AccountingPeriodPolicy policy(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        LocalDate today = AccountingCalendar.today(clock);
        LocalDate currentYear = AccountingCalendar.financialYearStart(today);
        LocalDate nextChangeFrom =
                AccountingPeriodRules.firstYearWithoutPeriods(periods.findLatest(), today).orElse(null);
        AccountingPeriodMode nextMode = nextChangeFrom == null ? null : periods.modeFor(tenantId, nextChangeFrom);
        return new AccountingPeriodPolicy(
                currentYear, periods.modeFor(tenantId, currentYear), nextChangeFrom, nextMode);
    }

    /**
     * The one place that decides where a ledger posting goes (R7). Call it inside the posting's own
     * transaction: the period stays locked until that transaction ends, so it cannot start closing
     * in between. V17's trigger checks the same rule again when the journal is inserted.
     *
     * <p>If the value date does not accept the posting, a {@link PostingSource#USER} posting fails. An
     * {@link PostingSource#AUTOMATED} one moves to today's date in India if today's period is
     * {@code OPEN} (R7.5), and fails only if that is not possible either, so its event can be retried.
     *
     * @throws AccountingPeriodConflictException if no period accepts the posting
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostingPeriod resolveForPosting(
            UUID tenantId, LocalDate valueDate, EntryKind entryKind, PostingSource source) {
        tenantSql.setTenant(tenantId);
        Optional<AccountingPeriod> period = periods.lockForPosting(valueDate);
        if (period.isPresent() && period.get().status().accepts(entryKind)) {
            return new PostingPeriod(period.get().id(), valueDate, valueDate);
        }
        if (source == PostingSource.AUTOMATED) {
            LocalDate today = AccountingCalendar.today(clock);
            Optional<AccountingPeriod> current = periods.lockForPosting(today)
                    .filter(candidate -> candidate.status() == PeriodStatus.OPEN);
            if (current.isPresent()) {
                return new PostingPeriod(current.get().id(), today, valueDate);
            }
        }
        throw new AccountingPeriodConflictException(period
                .map(found -> found.status() == PeriodStatus.CLOSING
                        ? "The accounting period is closing and accepts only adjustments"
                        : "The accounting period is closed")
                .orElse("No accounting period covers the posting date"));
    }
}
