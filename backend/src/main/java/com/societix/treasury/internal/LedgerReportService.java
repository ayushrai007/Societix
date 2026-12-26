package com.societix.treasury.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.LedgerReportRepository;
import com.societix.treasury.data.LedgerReportRepository.AccountRow;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.LedgerReports;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only ledger reports (SOC-110): the general ledger with a running balance, the cash and bank
 * books, the day book, the fiscal-year trial balance, TDS payable by section and PAN, and the GST
 * summary. Every query runs in the request's society under row-level security.
 *
 * <p>Each report runs in one repeatable-read transaction, so its opening balance, lines and closing
 * figures come from the same snapshot even while journals are being posted.
 */
@Service
public class LedgerReportService {

    /** Longest range a book, TDS or GST report reads in one request; larger ranges wait for SOC-25. */
    static final int MAX_RANGE_DAYS = 366;
    static final int MAX_PAGE = 500;
    private static final Pattern FINANCIAL_YEAR = Pattern.compile("^(\\d{4})-(\\d{2})$");

    private final TenantSql tenantSql;
    private final LedgerReportRepository reports;
    private final VendorSecretProtector secrets;

    public LedgerReportService(TenantSql tenantSql, LedgerReportRepository reports, VendorSecretProtector secrets) {
        this.tenantSql = tenantSql;
        this.reports = reports;
        this.secrets = secrets;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.GeneralLedger generalLedger(
            UUID tenantId, String accountCode, LocalDate from, LocalDate to, String cursor, int size) {
        range(from, to, Integer.MAX_VALUE);
        if (size < 1 || size > MAX_PAGE) {
            throw invalid("size must be between 1 and " + MAX_PAGE);
        }
        tenantSql.setTenant(tenantId);
        AccountRow account = reports.account(accountCode)
                .orElseThrow(() -> invalid("accountCode is not an account of the society"));
        return ledger(account, from, to, cursor, size);
    }

    /** Reads one account's entire range for a background export, with no cursor re-reads. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.GeneralLedger generalLedgerExport(UUID tenantId, String accountCode, LocalDate from, LocalDate to) {
        range(from, to, Integer.MAX_VALUE);
        tenantSql.setTenant(tenantId);
        AccountRow account = reports.account(accountCode)
                .orElseThrow(() -> invalid("accountCode is not an account of the society"));
        BigInteger opening = reports.balanceBefore(account, from);
        List<LedgerReports.LedgerLine> lines = reports.lines(account, from, to, opening, null, null, Integer.MAX_VALUE);
        BigInteger closing = lines.isEmpty() ? opening : lines.getLast().runningBalanceMinor();
        return new LedgerReports.GeneralLedger(new LedgerReports.Account(account.code(), account.name(), account.type()),
                from, to, opening, closing, List.copyOf(lines), null);
    }

    /** {@code book} is {@code CASH} or {@code BANK}. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.Book book(UUID tenantId, String book, LocalDate from, LocalDate to) {
        range(from, to, MAX_RANGE_DAYS);
        tenantSql.setTenant(tenantId);
        List<LedgerReports.GeneralLedger> accounts = new ArrayList<>();
        for (AccountRow account : reports.bookAccounts(book)) {
            accounts.add(ledger(account, from, to, null, Integer.MAX_VALUE - 1));
        }
        return new LedgerReports.Book(book, from, to, accounts);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.DayBook dayBook(UUID tenantId, LocalDate date) {
        if (date == null) {
            throw invalid("date is required");
        }
        tenantSql.setTenant(tenantId);
        Map<UUID, LedgerReports.DayJournal> journals = new LinkedHashMap<>();
        BigInteger debit = BigInteger.ZERO;
        BigInteger credit = BigInteger.ZERO;
        for (LedgerReportRepository.DayRow row : reports.day(date)) {
            journals.computeIfAbsent(row.transactionId(), id -> new LedgerReports.DayJournal(
                            id, row.description(), row.sourceType(), row.postedAt(), new ArrayList<>()))
                    .lines()
                    .add(new LedgerReports.DayLine(
                            row.accountCode(), row.accountName(), row.debitMinor(), row.creditMinor(), row.memo()));
            debit = debit.add(row.debitMinor());
            credit = credit.add(row.creditMinor());
        }
        return new LedgerReports.DayBook(date, List.copyOf(journals.values()), debit, credit);
    }

    /** {@code financialYear} such as {@code 2026-27}: 1 April 2026 to 31 March 2027. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.YearTrialBalance yearTrialBalance(UUID tenantId, String financialYear) {
        LocalDate from = financialYearStart(financialYear);
        LocalDate to = from.plusYears(1).minusDays(1);
        tenantSql.setTenant(tenantId);
        Map<String, String[]> names = new HashMap<>();
        List<LedgerReports.YearBalance> accounts = new ArrayList<>();
        BigInteger debit = BigInteger.ZERO;
        BigInteger credit = BigInteger.ZERO;
        BigInteger openingDebit = BigInteger.ZERO;
        BigInteger openingCredit = BigInteger.ZERO;
        BigInteger closingDebit = BigInteger.ZERO;
        BigInteger closingCredit = BigInteger.ZERO;
        for (Map.Entry<String, BigInteger[]> entry : reports.yearActivity(from, to, names).entrySet()) {
            BigInteger[] totals = entry.getValue();
            String[] account = names.get(entry.getKey());
            boolean debitNormal = account[1].equals("ASSET") || account[1].equals("EXPENSE");
            BigInteger openingNet = totals[0].subtract(totals[1]);
            BigInteger closingNet = openingNet.add(totals[2]).subtract(totals[3]);
            accounts.add(new LedgerReports.YearBalance(
                    entry.getKey(), account[0], account[1],
                    debitNormal ? openingNet : openingNet.negate(),
                    totals[2], totals[3],
                    debitNormal ? closingNet : closingNet.negate()));
            debit = debit.add(totals[2]);
            credit = credit.add(totals[3]);
            openingDebit = openingDebit.add(openingNet.max(BigInteger.ZERO));
            openingCredit = openingCredit.add(openingNet.min(BigInteger.ZERO).negate());
            closingDebit = closingDebit.add(closingNet.max(BigInteger.ZERO));
            closingCredit = closingCredit.add(closingNet.min(BigInteger.ZERO).negate());
        }
        boolean balanced = debit.equals(credit) && openingDebit.equals(openingCredit) && closingDebit.equals(closingCredit);
        return new LedgerReports.YearTrialBalance(financialYear, from, to, accounts, debit, credit, openingDebit,
                openingCredit, closingDebit, closingCredit, balanced, Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.TdsPayable tdsPayable(UUID tenantId, LocalDate from, LocalDate to) {
        range(from, to, MAX_RANGE_DAYS);
        tenantSql.setTenant(tenantId);
        List<LedgerReports.TdsLine> lines = new ArrayList<>();
        BigInteger total = BigInteger.ZERO;
        for (LedgerReportRepository.TdsRow row : reports.tds(from, to)) {
            String pan = row.panEncrypted() == null ? null : secrets.decrypt(VendorSecretProtector.Kind.PAN, row.panEncrypted());
            lines.add(new LedgerReports.TdsLine(row.section(), row.vendorId(), row.vendorName(), pan, row.payoutCount(),
                    row.baseAmountMinor(), row.tdsWithheldMinor()));
            total = total.add(row.tdsWithheldMinor());
        }
        return new LedgerReports.TdsPayable(from, to, lines, total);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerReports.GstSummary gstSummary(UUID tenantId, LocalDate from, LocalDate to) {
        range(from, to, MAX_RANGE_DAYS);
        tenantSql.setTenant(tenantId);
        List<LedgerReports.GstMonth> months = new ArrayList<>();
        BigInteger input = BigInteger.ZERO;
        for (LedgerReportRepository.GstRow row : reports.gstInput(from, to)) {
            months.add(new LedgerReports.GstMonth(row.month(), BigInteger.ZERO, row.inputTaxMinor(),
                    row.inputTaxMinor().negate()));
            input = input.add(row.inputTaxMinor());
        }
        return new LedgerReports.GstSummary(from, to, months, BigInteger.ZERO, input, input.negate());
    }

    private LedgerReports.GeneralLedger ledger(AccountRow account, LocalDate from, LocalDate to, String cursor, int size) {
        BigInteger opening = reports.balanceBefore(account, from);
        LocalDate afterDate = null;
        Long afterEntry = null;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = decode(cursor);
            afterDate = LocalDate.parse(parts[0]);
            afterEntry = Long.parseLong(parts[1]);
        }
        List<LedgerReports.LedgerLine> lines = reports.lines(account, from, to, opening, afterDate, afterEntry, size + 1);
        String next = null;
        if (lines.size() > size) {
            lines = lines.subList(0, size);
            LedgerReports.LedgerLine last = lines.getLast();
            next = encode(last.date() + "|" + last.entryId());
        }
        BigInteger closing = opening.add(reports.movement(account, from, to));
        return new LedgerReports.GeneralLedger(
                new LedgerReports.Account(account.code(), account.name(), account.type()),
                from, to, opening, closing, List.copyOf(lines), next);
    }

    static LocalDate financialYearStart(String financialYear) {
        Matcher matcher = financialYear == null ? null : FINANCIAL_YEAR.matcher(financialYear);
        if (matcher == null || !matcher.matches()) {
            throw invalid("financialYear must look like 2026-27");
        }
        int year = Integer.parseInt(matcher.group(1));
        if ((year + 1) % 100 != Integer.parseInt(matcher.group(2))) {
            throw invalid("financialYear must name two consecutive years, such as 2026-27");
        }
        return AccountingCalendar.financialYearStart(LocalDate.of(year, 4, 1));
    }

    private static void range(LocalDate from, LocalDate to, int maxDays) {
        if (from == null || to == null) {
            throw invalid("from and to are required");
        }
        if (from.isAfter(to)) {
            throw invalid("Report start date must be on or before end date");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > maxDays) {
            throw invalid("This report covers at most " + maxDays + " days per request");
        }
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String[] decode(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
            if (parts.length != 2) {
                throw invalid("cursor is not valid");
            }
            LocalDate.parse(parts[0]);
            Long.parseLong(parts[1]);
            return parts;
        } catch (IllegalArgumentException | DateTimeParseException exception) {
            throw invalid("cursor is not valid");
        }
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Invalid financial statement request", detail, "FINANCIAL-STATEMENT");
    }
}
