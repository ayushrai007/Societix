package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.LedgerVoucherRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.AccountingPeriodNotFoundException;
import com.societix.treasury.domain.AccountingPeriodRequestException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.JournalLine;
import com.societix.treasury.domain.LedgerVoucher;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.ToLongFunction;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manual vouchers (SOC-109). A treasurer or accountant drafts a voucher; a different user approves it, which posts
 * one journal under the SOC-100 period rules (an open period for the voucher's date, or {@code 409})
 * and gives it the next number of its type's series for the financial year. A draft can be rejected;
 * a posted voucher is never deleted and is corrected by a reversing voucher, approved the same way.
 */
@Service
public class LedgerVoucherService {

    private final TenantSql tenantSql;
    private final AccountingPeriodService periods;
    private final LedgerVoucherRepository vouchers;

    public LedgerVoucherService(
            TenantSql tenantSql, AccountingPeriodService periods, LedgerVoucherRepository vouchers) {
        this.tenantSql = tenantSql;
        this.periods = periods;
        this.vouchers = vouchers;
    }

    @Transactional
    public LedgerVoucher draft(
            UUID tenantId, UUID makerId, LedgerVoucher.Type type, LocalDate date, String narration, List<JournalLine> lines) {
        tenantSql.setTenant(tenantId);
        requireBalanced(lines);
        Map<String, Long> accounts = vouchers.activeAccounts(lines);
        if (!accounts.keySet().containsAll(lines.stream().map(JournalLine::accountCode).toList())) {
            throw new AccountingPeriodRequestException("Every accountCode must be an active account of the society");
        }
        LedgerVoucher voucher = draftOf(type, date, narration(narration), makerId, null, lines);
        vouchers.insertDraft(tenantId, voucher, accounts);
        return vouchers.findById(voucher.id()).orElseThrow();
    }

    /**
     * Drafts the reversal of a posted voucher: the same lines with debits and credits swapped, dated
     * {@code date}. A voucher has at most one reversal.
     */
    @Transactional
    public LedgerVoucher draftReversal(UUID tenantId, UUID makerId, UUID voucherId, LocalDate date, String narration) {
        tenantSql.setTenant(tenantId);
        LedgerVoucher original = vouchers.lock(voucherId).orElseThrow(LedgerVoucherService::notFound);
        if (original.status() != LedgerVoucher.Status.POSTED) {
            throw new AccountingPeriodConflictException("Only a posted voucher can be reversed");
        }
        if (original.reversesVoucherId() != null) {
            throw new AccountingPeriodConflictException(
                    "A reversing voucher cannot itself be reversed; draft a new voucher instead");
        }
        if (original.reversedByVoucherId() != null) {
            throw new AccountingPeriodConflictException("The voucher already has a reversing voucher");
        }
        if (date.isBefore(original.date())) {
            throw new AccountingPeriodRequestException("A reversal cannot be dated before the voucher it reverses");
        }
        List<JournalLine> swapped = original.lines().stream()
                .map(line -> new JournalLine(line.accountCode(), line.creditMinor(), line.debitMinor(), line.memo()))
                .toList();
        String text = narration == null || narration.isBlank()
                ? "Reversal of " + original.voucherNumber()
                : narration(narration);
        LedgerVoucher reversal = draftOf(original.type(), date, text, makerId, original.id(), swapped);
        try {
            vouchers.insertDraft(tenantId, reversal, vouchers.activeAccounts(swapped));
        } catch (DuplicateKeyException exception) {
            throw new AccountingPeriodConflictException("The voucher already has a reversing voucher");
        }
        return vouchers.findById(reversal.id()).orElseThrow();
    }

    @Transactional
    public LedgerVoucher approve(UUID tenantId, UUID checkerId, UUID voucherId) {
        tenantSql.setTenant(tenantId);
        LedgerVoucher voucher = vouchers.lock(voucherId).orElseThrow(LedgerVoucherService::notFound);
        if (voucher.status() != LedgerVoucher.Status.DRAFT) {
            throw new AccountingPeriodConflictException("The voucher is already " + voucher.status().name().toLowerCase());
        }
        if (voucher.makerId().equals(checkerId)) {
            throw new AccountingPeriodConflictException("A different user must approve the voucher");
        }
        if (!vouchers.linesUseActiveAccounts(voucherId)) {
            throw new AccountingPeriodConflictException("A line's account is no longer active");
        }
        UUID reversesTransaction = null;
        if (voucher.reversesVoucherId() != null) {
            reversesTransaction = vouchers.findById(voucher.reversesVoucherId()).orElseThrow().ledgerTransactionId();
        }
        PostingPeriod period = periods.resolveForPosting(tenantId, voucher.date(), EntryKind.ORDINARY, PostingSource.USER);
        LocalDate financialYear = AccountingCalendar.financialYearStart(period.postingDate());
        String number = voucher.type().number(financialYear, vouchers.nextNumber(tenantId, voucher.type(), financialYear));
        UUID transaction = vouchers.insertJournal(
                tenantId, voucher, period, financialYear, number, checkerId, reversesTransaction);
        vouchers.markPosted(voucherId, checkerId, now(), transaction, financialYear, number);
        return vouchers.findById(voucherId).orElseThrow();
    }

    /** The maker withdraws a draft, or another user turns it down. Nothing is posted. */
    @Transactional
    public LedgerVoucher reject(UUID tenantId, UUID userId, UUID voucherId, String reason) {
        tenantSql.setTenant(tenantId);
        LedgerVoucher voucher = vouchers.lock(voucherId).orElseThrow(LedgerVoucherService::notFound);
        if (voucher.status() != LedgerVoucher.Status.DRAFT) {
            throw new AccountingPeriodConflictException("The voucher is already " + voucher.status().name().toLowerCase());
        }
        if (reason == null || reason.isBlank()) {
            throw new AccountingPeriodRequestException("A reason is required");
        }
        vouchers.markRejected(voucherId, userId, now(), reason.trim());
        return vouchers.findById(voucherId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public LedgerVoucher get(UUID tenantId, UUID voucherId) {
        tenantSql.setTenant(tenantId);
        return vouchers.findById(voucherId).orElseThrow(LedgerVoucherService::notFound);
    }

    @Transactional(readOnly = true)
    public List<LedgerVoucher> page(UUID tenantId, LedgerVoucher.Status status, int limit, int offset) {
        tenantSql.setTenant(tenantId);
        return vouchers.page(status, limit, offset);
    }

    private static LedgerVoucher draftOf(
            LedgerVoucher.Type type, LocalDate date, String narration, UUID makerId, UUID reverses, List<JournalLine> lines) {
        if (type == null || date == null) {
            throw new AccountingPeriodRequestException("type and date are required");
        }
        return new LedgerVoucher(UUID.randomUUID(), type, date, narration, LedgerVoucher.Status.DRAFT, makerId, now(),
                reverses, null, null, null, null, null, null, null, lines);
    }

    private static void requireBalanced(List<JournalLine> lines) {
        if (lines == null || lines.size() < 2 || !total(lines, JournalLine::debitMinor).equals(total(lines, JournalLine::creditMinor))) {
            throw new AccountingPeriodRequestException(
                    "A voucher needs at least two lines with equal total debits and credits");
        }
    }

    private static BigInteger total(List<JournalLine> lines, ToLongFunction<JournalLine> amount) {
        return lines.stream().map(line -> BigInteger.valueOf(amount.applyAsLong(line))).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private static String narration(String narration) {
        if (narration == null || narration.isBlank()) {
            throw new AccountingPeriodRequestException("narration is required");
        }
        return narration.trim();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static AccountingPeriodNotFoundException notFound() {
        return new AccountingPeriodNotFoundException("The voucher was not found");
    }
}
