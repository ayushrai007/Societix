package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.data.AccountingPeriodRepository;
import com.societix.treasury.data.AccountingPeriodRepository.Event;
import com.societix.treasury.data.AccountingPeriodRequestRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriod;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequest;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.PeriodChange;
import com.societix.treasury.domain.PeriodRequestKind;
import com.societix.treasury.domain.PeriodRequestStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maker-checker changes to a society's accounting periods: a mode change, or creating or editing a
 * manual period. Nothing changes until a different user approves.
 *
 * <p>Each request is checked when it is raised, so the maker hears about a problem early, and again on
 * approval, because periods may have changed in between. Approvals hold the society's period lock, so
 * they run one at a time and never alongside the daily job's generation.
 */
@Service
public class AccountingPeriodRequestService {

    private final TenantSql tenantSql;
    private final AccountingPeriodRepository periods;
    private final AccountingPeriodRequestRepository requests;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final Clock clock = Clock.systemUTC();

    public AccountingPeriodRequestService(
            TenantSql tenantSql,
            AccountingPeriodRepository periods,
            AccountingPeriodRequestRepository requests,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.requests = requests;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** One request of the society, whatever its status. */
    @Transactional(readOnly = true)
    public AccountingPeriodRequest get(UUID tenantId, UUID requestId) {
        tenantSql.setTenant(tenantId);
        return requests.findById(requestId)
                .orElseThrow(() -> new AccountingPeriodNotFoundException("Accounting period request was not found"));
    }

    @Transactional
    public AccountingPeriodRequest raise(
            UUID tenantId, UUID makerId, PeriodChange change, String reason, String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = requireKey(idempotencyKey);
        String trimmedReason = reason == null || reason.isBlank() ? null : reason.trim();
        Optional<AccountingPeriodRequest> existing = requests.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return replay(existing.get(), makerId, change, trimmedReason);
        }

        LocalDate effectiveFrom = null;
        switch (change.kind()) {
            case MODE_CHANGE -> effectiveFrom = checkModeChange(tenantId, change.mode());
            case MANUAL_CREATE -> checkManualCreate(tenantId, change);
            case MANUAL_EDIT -> checkManualEdit(change);
        }
        AccountingPeriodRequest request = new AccountingPeriodRequest(
                UUID.randomUUID(), change, change.periodId(), effectiveFrom, trimmedReason,
                PeriodRequestStatus.PENDING, makerId, now(), null, null, null, null);
        if (!requests.insert(tenantId, request, key)) {
            return replay(requests.findByIdempotencyKey(key).orElseThrow(), makerId, change, trimmedReason);
        }
        periods.appendEvent(tenantId, new Event("REQUEST_RAISED", makerId, request.periodId(), request.id(),
                effectiveFrom, null, "PENDING", trimmedReason));
        outbox.append(new OutboxEvent(tenantId, "treasury.period.request-raised", payload(request)));
        return request;
    }

    @Transactional
    public AccountingPeriodRequest approve(
            UUID tenantId, UUID checkerId, UUID requestId, String idempotencyKey) {
        return decide(tenantId, checkerId, requestId, idempotencyKey, PeriodRequestStatus.APPROVED, null);
    }

    @Transactional
    public AccountingPeriodRequest reject(
            UUID tenantId, UUID checkerId, UUID requestId, String reason, String idempotencyKey) {
        return decide(
                tenantId, checkerId, requestId, idempotencyKey, PeriodRequestStatus.REJECTED, reason.trim());
    }

    private AccountingPeriodRequest decide(
            UUID tenantId,
            UUID checkerId,
            UUID requestId,
            String idempotencyKey,
            PeriodRequestStatus decision,
            String decisionReason) {
        tenantSql.setTenant(tenantId);
        String key = requireKey(idempotencyKey);
        periods.lockSociety(tenantId);
        AccountingPeriodRequest current = requests.findForUpdate(requestId)
                .orElseThrow(() -> new AccountingPeriodNotFoundException("Accounting period request was not found"));
        if (current.makerId().equals(checkerId)) {
            throw new AccountingPeriodConflictException("The maker cannot decide their own request");
        }
        if (current.status() != PeriodRequestStatus.PENDING) {
            if (checkerId.equals(current.checkerId()) && key.equals(current.decisionIdempotencyKey())) {
                if (current.status() == decision && Objects.equals(decisionReason, current.decisionReason())) {
                    return current;
                }
                throw new AccountingPeriodConflictException(
                        "The idempotency key is already used for another decision");
            }
            throw new AccountingPeriodConflictException("The request was already decided");
        }
        if (requests.isDecisionKeyUsed(key)) {
            throw new AccountingPeriodConflictException("The idempotency key is already used for another decision");
        }

        Long periodId = current.periodId();
        LocalDate effectiveFrom = current.effectiveFrom();
        if (decision == PeriodRequestStatus.APPROVED) {
            PeriodChange change = current.change();
            switch (change.kind()) {
                case MODE_CHANGE -> effectiveFrom = checkModeChange(tenantId, change.mode());
                case MANUAL_CREATE -> periodId = createManualPeriod(tenantId, checkerId, current);
                case MANUAL_EDIT -> editManualPeriod(tenantId, checkerId, current);
            }
        }
        AccountingPeriodRequest decided = new AccountingPeriodRequest(
                current.id(), current.change(), periodId, effectiveFrom, current.reason(), decision,
                current.makerId(), current.requestedAt(), checkerId, decisionReason, key, now());
        requests.saveDecision(decided);
        periods.appendEvent(tenantId, new Event("REQUEST_" + decision.name(), checkerId, periodId, current.id(),
                effectiveFrom, "PENDING", decision.name(), decisionReason));
        outbox.append(new OutboxEvent(tenantId, "treasury.period.request-decided", payload(decided)));
        if (decision == PeriodRequestStatus.APPROVED && current.change().kind() == PeriodRequestKind.MODE_CHANGE) {
            applyModeChange(tenantId, checkerId, decided);
        }
        return decided;
    }

    /** Returns the first financial year the mode would apply to: the first one without periods. */
    private LocalDate checkModeChange(UUID tenantId, AccountingPeriodMode mode) {
        LocalDate effectiveFrom = AccountingPeriodRules.firstYearWithoutPeriods(
                        periods.findLatest(), AccountingCalendar.today(clock))
                .orElseThrow(() -> new AccountingPeriodConflictException(
                        "The last manual period must end on 31 March before the mode can change"));
        if (periods.modeFor(tenantId, effectiveFrom) == mode) {
            throw new AccountingPeriodConflictException(
                    "The society already uses this mode from " + effectiveFrom);
        }
        return effectiveFrom;
    }

    private void applyModeChange(UUID tenantId, UUID checkerId, AccountingPeriodRequest request) {
        LocalDate effectiveFrom = request.effectiveFrom();
        AccountingPeriodMode previous = periods.modeFor(tenantId, effectiveFrom);
        AccountingPeriodMode mode = request.change().mode();
        periods.insertPolicy(tenantId, effectiveFrom, mode, request.id());
        periods.appendEvent(tenantId, new Event("MODE_CHANGED", checkerId, null, request.id(), effectiveFrom,
                previous.name(), mode.name(), request.reason()));
        outbox.append(new OutboxEvent(tenantId, "treasury.period.mode-changed", jsonMapper.createObjectNode()
                .put("requestId", request.id().toString())
                .put("fromMode", previous.name())
                .put("toMode", mode.name())
                .put("effectiveFrom", effectiveFrom.toString())));
        // A society leaving MANUAL may already need periods for the current year; otherwise this creates
        // nothing. As at onboarding, the daily job adds the next year from 1 March.
        periods.ensurePeriods(tenantId, AccountingCalendar.financialYearStart(AccountingCalendar.today(clock)));
    }

    private void checkManualCreate(UUID tenantId, PeriodChange change) {
        LocalDate yearStart = AccountingCalendar.financialYearStart(change.startsOn());
        if (periods.modeFor(tenantId, yearStart) != AccountingPeriodMode.MANUAL) {
            throw new AccountingPeriodConflictException(
                    "The society does not use MANUAL periods in the financial year from " + yearStart);
        }
        Optional<AccountingPeriod> latest = periods.findLatest();
        if (latest.isEmpty()) {
            // Requests only append, so earlier dates of the year could never get a period later.
            if (!change.startsOn().equals(yearStart)) {
                throw new AccountingPeriodConflictException(
                        "A society's first manual period must start on " + yearStart);
            }
            return;
        }
        LocalDate expected = latest.get().endsOn().plusDays(1);
        if (change.startsOn().isBefore(expected)) {
            throw new AccountingPeriodConflictException(
                    "The period overlaps an existing one; it must start on " + expected);
        }
        if (change.startsOn().isAfter(expected)) {
            throw new AccountingPeriodConflictException(
                    "The period would leave a gap; it must start on " + expected);
        }
    }

    private long createManualPeriod(UUID tenantId, UUID checkerId, AccountingPeriodRequest request) {
        PeriodChange change = request.change();
        checkManualCreate(tenantId, change);
        LocalDate yearStart = AccountingCalendar.financialYearStart(change.startsOn());
        long periodId = periods.insertManual(tenantId, change.startsOn(), change.endsOn());
        periods.appendEvent(tenantId, new Event("PERIOD_CREATED", checkerId, periodId, request.id(), yearStart,
                null, "OPEN", request.reason()));
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("financialYearStart", yearStart.toString())
                .put("origin", "MANUAL")
                .put("requestId", request.id().toString());
        payload.putArray("periods").addObject()
                .put("periodId", periodId)
                .put("startsOn", change.startsOn().toString())
                .put("endsOn", change.endsOn().toString());
        outbox.append(new OutboxEvent(tenantId, "treasury.period.created", payload));
        return periodId;
    }

    /** The periods an edit touches. {@code next} is null when the latest period's end moves. */
    private record Edit(AccountingPeriod period, AccountingPeriod next) {}

    private Edit checkManualEdit(PeriodChange change) {
        AccountingPeriod period = periods.findById(change.periodId())
                .orElseThrow(() -> new AccountingPeriodNotFoundException("Accounting period was not found"));
        LocalDate endsOn = change.endsOn();
        if (!period.isEditable()) {
            throw new AccountingPeriodConflictException("Only an open manual period can be edited");
        }
        if (endsOn.equals(period.endsOn())) {
            throw new AccountingPeriodConflictException("The period already ends on " + endsOn);
        }
        if (endsOn.isBefore(period.startsOn())
                || !AccountingCalendar.withinOneFinancialYear(period.startsOn(), endsOn)) {
            throw new AccountingPeriodConflictException(
                    "The new end date must be on or after the period's start and in the same financial year");
        }
        AccountingPeriod next = periods.findStartingOn(period.endsOn().plusDays(1)).orElse(null);
        if (next != null) {
            if (!next.isEditable()) {
                throw new AccountingPeriodConflictException("The next period is not an open manual period");
            }
            if (!endsOn.isBefore(next.endsOn())) {
                throw new AccountingPeriodConflictException("The new end date would swallow the next period");
            }
            if (!AccountingCalendar.withinOneFinancialYear(endsOn.plusDays(1), next.endsOn())) {
                throw new AccountingPeriodConflictException("The next period must stay inside its financial year");
            }
        }
        if (periods.hasPostingOutside(period.id(), period.startsOn(), endsOn)
                || (next != null && periods.hasPostingOutside(next.id(), endsOn.plusDays(1), next.endsOn()))) {
            throw new AccountingPeriodConflictException("The edit would leave a posting outside its period");
        }
        return new Edit(period, next);
    }

    private void editManualPeriod(UUID tenantId, UUID checkerId, AccountingPeriodRequest request) {
        LocalDate endsOn = request.change().endsOn();
        // Wait for postings in progress first; new ones then wait for this edit.
        periods.lockForEdit(request.change().periodId());
        Edit edit = checkManualEdit(request.change());
        AccountingPeriod period = edit.period();
        AccountingPeriod next = edit.next();
        // Shrink one side before growing the other: the database never allows an overlap, even briefly.
        if (next != null && endsOn.isAfter(period.endsOn())) {
            periods.updateDates(next.id(), endsOn.plusDays(1), next.endsOn());
            periods.updateDates(period.id(), period.startsOn(), endsOn);
        } else {
            periods.updateDates(period.id(), period.startsOn(), endsOn);
            if (next != null) {
                periods.updateDates(next.id(), endsOn.plusDays(1), next.endsOn());
            }
        }
        appendEdited(tenantId, checkerId, request, period);
        if (next != null) {
            appendEdited(tenantId, checkerId, request, next);
        }
    }

    private void appendEdited(
            UUID tenantId, UUID checkerId, AccountingPeriodRequest request, AccountingPeriod period) {
        periods.appendEvent(tenantId, new Event("PERIOD_EDITED", checkerId, period.id(), request.id(),
                period.financialYearStart(), "OPEN", "OPEN", request.reason()));
    }

    private AccountingPeriodRequest replay(
            AccountingPeriodRequest existing, UUID makerId, PeriodChange change, String reason) {
        if (!existing.makerId().equals(makerId)
                || !existing.change().equals(change)
                || !Objects.equals(existing.reason(), reason)) {
            throw new AccountingPeriodConflictException("The idempotency key is already used for another request");
        }
        return existing;
    }

    /** PostgreSQL keeps microseconds, so a replayed response is identical to the first one. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String requireKey(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw new AccountingPeriodRequestException("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }


    /** Ids and dates only: the free-text reasons stay in the database. */
    private ObjectNode payload(AccountingPeriodRequest request) {
        PeriodChange change = request.change();
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("requestId", request.id().toString())
                .put("kind", change.kind().name())
                .put("status", request.status().name())
                .put("makerId", request.makerId().toString());
        if (change.mode() != null) {
            payload.put("mode", change.mode().name());
            payload.put("effectiveFrom", request.effectiveFrom().toString());
        }
        if (request.periodId() != null) {
            payload.put("periodId", request.periodId());
        }
        if (change.startsOn() != null) {
            payload.put("startsOn", change.startsOn().toString());
        }
        if (change.endsOn() != null) {
            payload.put("endsOn", change.endsOn().toString());
        }
        if (request.checkerId() != null) {
            payload.put("checkerId", request.checkerId().toString());
        }
        return payload;
    }
}
