package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.LedgerAdjustmentRepository;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.LedgerAdjustment;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Posts a treasurer's manual adjustment, the only kind of entry a {@code CLOSING} period accepts. */
@Service
public class LedgerAdjustmentService {

    private final TenantSql tenantSql;
    private final AccountingPeriodService periods;
    private final LedgerAdjustmentRepository adjustments;

    public LedgerAdjustmentService(
            TenantSql tenantSql, AccountingPeriodService periods, LedgerAdjustmentRepository adjustments) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.adjustments = adjustments;
    }

    @Transactional
    public LedgerAdjustment post(
            UUID tenantId,
            UUID actorId,
            LocalDate date,
            String reason,
            List<JournalLine> lines,
            String idempotencyKey) {
        tenantSql.setTenant(tenantId);
        String key = AccountingPeriodRules.requireKey(idempotencyKey);
        String trimmedReason = reason.trim();
        JournalLine.requireBalanced(lines);

        // Before the period check: a repeat must return the posted journal even after its period closed.
        Optional<LedgerAdjustment> existing = adjustments.findByIdempotencyKey(key);
        if (existing.isEmpty()) {
            Map<String, Long> accounts = accounts(lines);
            PostingPeriod period =
                    periods.resolveForPosting(tenantId, date, EntryKind.ADJUSTMENT, PostingSource.USER);
            boolean posted = adjustments.insert(tenantId, period, trimmedReason, actorId, key, lines, accounts);
            existing = adjustments.findByIdempotencyKey(key);
            if (posted) {
                return existing.orElseThrow();
            }
        }
        LedgerAdjustment earlier = existing.orElseThrow();
        if (!earlier.postedBy().equals(actorId)
                || !earlier.date().equals(date)
                || !earlier.reason().equals(trimmedReason)
                || !earlier.lines().equals(lines)) {
            throw new AccountingPeriodConflictException("The idempotency key is already used for another adjustment");
        }
        return earlier;
    }

    /** One posted adjustment of the society, as {@code POST}'s {@code Location} names it. */
    @Transactional(readOnly = true)
    public LedgerAdjustment get(UUID tenantId, UUID adjustmentId) {
        tenantSql.setTenant(tenantId);
        return adjustments.findById(adjustmentId)
                .orElseThrow(() -> new AccountingPeriodNotFoundException("The ledger adjustment was not found"));
    }

    private Map<String, Long> accounts(List<JournalLine> lines) {
        Set<String> codes = lines.stream().map(JournalLine::accountCode).collect(Collectors.toSet());
        Map<String, Long> accounts = adjustments.findActiveAccounts(codes);
        if (!accounts.keySet().containsAll(codes)) {
            throw new AccountingPeriodRequestException("Every accountCode must be an active account of the society");
        }
        return accounts;
    }
}
