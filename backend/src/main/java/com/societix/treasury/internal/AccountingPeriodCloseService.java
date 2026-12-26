package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.data.AccountingPeriodRepository.CloseStep;
import com.societix.treasury.data.AccountingPeriodRepository.Event;
import com.societix.treasury.data.AccountingPeriodRequestRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequest;
import com.societix.treasury.domain.FinancialYearStatus;
import com.societix.treasury.domain.PeriodStatus;
import com.societix.treasury.posting.PeriodCloseGuard;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Closes accounting periods with two people, and applies an approved reopen or financial-year close.
 *
 * <p>Every step holds the society's period lock, so it never runs alongside another step, an approval or
 * the daily job. It then locks the period row itself, which waits for postings already in progress and
 * makes later ones see the new status. V17 and V22 check each transition again in the database.
 *
 * <p>Lock order: the society's period lock, then the period row, then the {@link PeriodCloseGuard}s, which
 * only read. A module whose writes change a guard's answer takes the same society lock through
 * {@link com.societix.treasury.posting.PeriodCloseLock} before it writes, after its own row locks, so a
 * guard reads either the write or a state the write waits behind (SOC-202).
 */
@Service
public class AccountingPeriodCloseService {

    static final String CLOSING_STARTED = "treasury.period.closing-started";
    static final String CLOSED = "treasury.period.closed";
    static final String CLOSE_REJECTED = "treasury.period.close-rejected";
    static final String REOPENED = "treasury.period.reopened";

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository periods;
    private final AccountingPeriodRequestRepository requests;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final List<PeriodCloseGuard> guards;
    private final Clock clock = Clock.systemUTC();

    public AccountingPeriodCloseService(
            TenantSql tenantSql,
            AccountingPeriodRepository periods,
            AccountingPeriodRequestRepository requests,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            List<PeriodCloseGuard> guards) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.requests = requests;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.guards = List.copyOf(guards);
    }

    @Transactional
    public AccountingPeriod startClose(UUID tenantId, UUID actorId, long periodId, String idempotencyKey) {
        CloseStep step = new CloseStep("CLOSING_STARTED", actorId, periodId, null);
        return perform(tenantId, step, idempotencyKey, CLOSING_STARTED, period -> {
            if (period.status() != PeriodStatus.OPEN) {
                throw new AccountingPeriodConflictException("Only an open accounting period can start closing");
            }
            if (!period.endsOn().isBefore(AccountingCalendar.today(clock))) {
                throw new AccountingPeriodConflictException(
                        "The accounting period has not ended yet; it ends on " + period.endsOn());
            }
            periods.findFirstUnclosedBefore(period.startsOn()).ifPresent(earlier -> {
                throw new AccountingPeriodConflictException(
                        "Periods close in date order; close " + label(earlier) + " first");
            });
            requireNoGuardKeepsOpen(tenantId, period);
            return period.closing(actorId, AccountingPeriodRules.now(clock));
        });
    }

    @Transactional
    public AccountingPeriod confirmClose(UUID tenantId, UUID actorId, long periodId, String idempotencyKey) {
        CloseStep step = new CloseStep("PERIOD_CLOSED", actorId, periodId, null);
        return perform(tenantId, step, idempotencyKey, CLOSED, period -> {
            requireClosing(period);
            if (actorId.equals(period.closingStartedBy())) {
                throw new AccountingPeriodConflictException(
                        "The person who started the close cannot confirm it");
            }
            if (!periods.isBalanced(tenantId, periodId)) {
                throw new AccountingPeriodConflictException(
                        "The accounting period cannot close: its total debits and credits differ");
            }
            requireNoGuardKeepsOpen(tenantId, period);
            return period.closed(actorId, AccountingPeriodRules.now(clock));
        });
    }

    /** @param mayConfirm whether the actor holds a role that can confirm a close */
    @Transactional
    public AccountingPeriod rejectClose(
            UUID tenantId, UUID actorId, boolean mayConfirm, long periodId, String reason, String idempotencyKey) {
        CloseStep step = new CloseStep("CLOSE_REJECTED", actorId, periodId, reason.trim());
        return perform(tenantId, step, idempotencyKey, CLOSE_REJECTED, period -> {
            requireClosing(period);
            if (!mayConfirm && !actorId.equals(period.closingStartedBy())) {
                throw new AccessDeniedException("Only the starter or a confirmer can reject a close");
            }
            // It would otherwise let one person turn an approved reopen into an OPEN period (R6.3).
            if (requests.wasReopened(periodId)) {
                throw new AccountingPeriodConflictException(
                        "A reopened accounting period accepts adjustments only and must be closed again");
            }
            return period.opened();
        });
    }

    /**
     * Another module's check, such as an import that is not yet verified (SOC-202), keeps the period open.
     * Runs under the society's period lock, so a verification run or acceptance is published either before
     * this read or after this step commits.
     */
    private void requireNoGuardKeepsOpen(UUID tenantId, AccountingPeriod period) {
        for (PeriodCloseGuard guard : guards) {
            guard.reasonToKeepOpen(tenantId, period.startsOn(), period.endsOn()).ifPresent(reason -> {
                throw new AccountingPeriodConflictException(reason);
            });
        }
    }

    private AccountingPeriod perform(
            UUID tenantId,
            CloseStep step,
            String idempotencyKey,
            String eventType,
            UnaryOperator<AccountingPeriod> transition) {
        tenantSql.setTenant(tenantId);
        String key = AccountingPeriodRules.requireKey(idempotencyKey);
        periods.lockSociety(tenantId);
        Optional<CloseStep> earlier = periods.findCloseStep(key);
        if (earlier.isPresent()) {
            if (!earlier.get().equals(step)) {
                throw new AccountingPeriodConflictException("The idempotency key is already used for another action");
            }
            return periods.findById(step.periodId()).orElseThrow(AccountingPeriodCloseService::periodNotFound);
        }
        AccountingPeriod before = periods.lockForTransition(step.periodId())
                .orElseThrow(AccountingPeriodCloseService::periodNotFound);
        AccountingPeriod after = transition.apply(before);
        save(tenantId, before, after, step, null, key, eventType);
        return after;
    }

    /** Checked when a reopen is requested and again when it is approved. Locks the period. */
    void checkReopen(long periodId) {
        AccountingPeriod period = periods.lockForTransition(periodId)
                .orElseThrow(AccountingPeriodCloseService::periodNotFound);
        if (period.status() != PeriodStatus.CLOSED) {
            throw new AccountingPeriodConflictException("Only a closed accounting period can be reopened");
        }
        requireOpenYear(period.financialYearStart());
        periods.findFirstClosingOrClosedAfter(period.startsOn()).ifPresent(later -> {
            throw new AccountingPeriodConflictException(later.status() == PeriodStatus.CLOSING
                    ? "The period cannot be reopened while " + label(later) + " is closing"
                    : "Only the most recent closed accounting period can be reopened");
        });
    }

    /**
     * Returns the period to {@code CLOSING}, never to {@code OPEN}, so it accepts adjustments only until
     * it is closed again. The request's maker counts as the starter, so somebody else must confirm.
     */
    void reopen(UUID tenantId, AccountingPeriodRequest approved) {
        AccountingPeriod before = periods.lockForTransition(approved.periodId())
                .orElseThrow(AccountingPeriodCloseService::periodNotFound);
        AccountingPeriod after = before.closing(approved.makerId(), approved.decidedAt());
        CloseStep step = new CloseStep("PERIOD_REOPENED", approved.checkerId(), before.id(), approved.reason());
        save(tenantId, before, after, step, approved.id(), null, REOPENED);
    }

    /**
     * Checked when a financial-year close is requested and again when it is approved.
     *
     * @param requestId the request being approved, which is itself still pending; null when raising it
     */
    void checkFinancialYearClose(LocalDate yearStart, UUID requestId) {
        requireOpenYear(yearStart);
        periods.findFirstUnclosedInYear(yearStart).ifPresent(unclosed -> {
            throw new AccountingPeriodConflictException(
                    "Every accounting period of the financial year must be closed first; " + label(unclosed)
                            + " is " + unclosed.status());
        });
        // A closed year accepts no new period, so closing a partly covered year would leave a permanent gap.
        if (!periods.coversWholeYear(yearStart)) {
            throw new AccountingPeriodConflictException(
                    "The accounting periods of the financial year must cover every day from " + yearStart + " to "
                            + yearStart.plusYears(1).minusDays(1) + " without a gap");
        }
        if (requests.hasPendingOtherThan(requestId)) {
            throw new AccountingPeriodConflictException(
                    "Another accounting period request is pending; approve or reject it first");
        }
    }

    void closeFinancialYear(UUID tenantId, AccountingPeriodRequest approved) {
        LocalDate yearStart = approved.financialYearStart();
        Instant closedAt = approved.decidedAt();
        periods.closeFinancialYear(yearStart, approved.checkerId(), closedAt);
        periods.appendEvent(tenantId, new Event("FINANCIAL_YEAR_CLOSED", approved.checkerId(), null, approved.id(),
                yearStart, FinancialYearStatus.OPEN.name(), FinancialYearStatus.CLOSED.name(), approved.reason()));
        outbox.append(new OutboxEvent(tenantId, "treasury.financial-year.closed", jsonMapper.createObjectNode()
                .put("financialYearStart", yearStart.toString())
                .put("requestId", approved.id().toString())
                .put("actorId", approved.checkerId().toString())));
    }

    private void save(
            UUID tenantId,
            AccountingPeriod before,
            AccountingPeriod after,
            CloseStep step,
            UUID requestId,
            String idempotencyKey,
            String eventType) {
        periods.saveStatus(after);
        periods.appendEvent(
                tenantId,
                new Event(step.action(), step.actorId(), after.id(), requestId, after.financialYearStart(),
                        before.status().name(), after.status().name(), step.reason()),
                idempotencyKey);
        // Ids and dates only: the free-text reason stays in the database.
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("periodId", after.id())
                .put("startsOn", after.startsOn().toString())
                .put("endsOn", after.endsOn().toString())
                .put("financialYearStart", after.financialYearStart().toString())
                .put("fromStatus", before.status().name())
                .put("toStatus", after.status().name())
                .put("actorId", step.actorId().toString());
        if (requestId != null) {
            payload.put("requestId", requestId.toString());
        }
        // One literal call per type, so the SOC-24 registry check can see every type this class writes.
        outbox.append(switch (eventType) {
            case CLOSING_STARTED -> new OutboxEvent(tenantId, CLOSING_STARTED, payload);
            case CLOSED -> new OutboxEvent(tenantId, CLOSED, payload);
            case CLOSE_REJECTED -> new OutboxEvent(tenantId, CLOSE_REJECTED, payload);
            case REOPENED -> new OutboxEvent(tenantId, REOPENED, payload);
            default -> throw new IllegalArgumentException("Not a period close event: " + eventType);
        });
    }

    private void requireOpenYear(LocalDate yearStart) {
        FinancialYearStatus status = periods.findFinancialYearStatus(yearStart)
                .orElseThrow(() -> new AccountingPeriodNotFoundException("Financial year was not found"));
        if (status == FinancialYearStatus.CLOSED) {
            throw new AccountingPeriodConflictException(
                    "The financial year from " + yearStart + " is permanently closed");
        }
    }

    private static void requireClosing(AccountingPeriod period) {
        if (period.status() != PeriodStatus.CLOSING) {
            throw new AccountingPeriodConflictException("The accounting period is not closing");
        }
    }

    private static String label(AccountingPeriod period) {
        return AccountingCalendar.label(period.startsOn(), period.endsOn());
    }

    private static AccountingPeriodNotFoundException periodNotFound() {
        return new AccountingPeriodNotFoundException("Accounting period was not found");
    }
}
