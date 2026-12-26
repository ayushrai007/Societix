package com.societix.treasury.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.reports.ReportDefinition;
import com.societix.platform.reports.ReportTable;
import com.societix.treasury.domain.FinancialStatementCalculator.AccountBalance;
import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheet;
import com.societix.treasury.domain.FinancialStatementCalculator.BalanceSheetLine;
import com.societix.treasury.domain.FinancialStatementCalculator.ProfitAndLoss;
import com.societix.treasury.domain.FinancialStatementCalculator.TrialBalance;
import com.societix.treasury.domain.LedgerReports;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The ledger reports that can be run in the background as a file (SOC-25). Each one writes the same
 * figures as its endpoint in docs/api/reports.md, for the same roles. Amounts are whole paise.
 */
@Configuration(proxyBeanMethods = false)
class LedgerReportExports {

    private static final Set<Role> STATEMENT_READERS =
            Set.of(Role.TREASURER, Role.SECRETARY, Role.AUDITOR, Role.ACCOUNTANT);
    private static final Set<Role> TAX_READERS = Set.of(Role.TREASURER, Role.AUDITOR, Role.ACCOUNTANT);
    private static final String FROM = "from";
    private static final String TO = "to";
    private static final String DATE = "date";
    private static final String ACCOUNT_CODE = "accountCode";
    private static final String FINANCIAL_YEAR = "financialYear";
    private static final String TOTAL = "Total";
    private static final String SECTION = "Section";
    private static final String CODE = "Account code";
    private static final String NAME = "Account name";
    private static final String TYPE = "Account type";
    private static final String DEBIT = "Debit (paise)";
    private static final String CREDIT = "Credit (paise)";
    private static final String OPENING = "Opening balance (paise)";
    private static final String CLOSING = "Closing balance (paise)";
    private static final List<String> LEDGER_COLUMNS = List.of(CODE, NAME, "Date", "Transaction", "Description", "Memo",
            DEBIT, CREDIT, "Running balance (paise)");

    private final FinancialStatementService statements;
    private final LedgerReportService reports;

    LedgerReportExports(FinancialStatementService statements, LedgerReportService reports) {
        this.statements = statements;
        this.reports = reports;
    }

    /** A period trial balance for {@code from} and {@code to}, or a fiscal-year one for {@code financialYear}. */
    @Bean
    ReportDefinition trialBalanceExport() {
        return new Export("TRIAL_BALANCE", "Trial balance", STATEMENT_READERS, given -> {
            if (given.containsKey(FINANCIAL_YEAR)) {
                return only(given, FINANCIAL_YEAR);
            }
            return range(given);
        }, (tenant, parameters) -> parameters.containsKey(FINANCIAL_YEAR)
                ? yearTrialBalance(reports.yearTrialBalance(tenant, parameters.get(FINANCIAL_YEAR)))
                : trialBalance(statements.trialBalance(tenant, date(parameters, FROM), date(parameters, TO))));
    }

    @Bean
    ReportDefinition incomeAndExpenditureExport() {
        return new Export("INCOME_AND_EXPENDITURE", "Income and expenditure", STATEMENT_READERS,
                LedgerReportExports::range, (tenant, parameters) -> incomeAndExpenditure(
                        statements.profitAndLoss(tenant, date(parameters, FROM), date(parameters, TO))));
    }

    @Bean
    ReportDefinition balanceSheetExport() {
        return new Export("BALANCE_SHEET", "Balance sheet", STATEMENT_READERS, LedgerReportExports::range,
                (tenant, parameters) -> balanceSheet(
                        statements.balanceSheet(tenant, date(parameters, FROM), date(parameters, TO))));
    }

    /** One account's whole ledger for the range, however long: the pages are read one after another. */
    @Bean
    ReportDefinition generalLedgerExport() {
        return new Export("GENERAL_LEDGER", "General ledger", STATEMENT_READERS, given -> {
            Map<String, String> fixed = only(given, ACCOUNT_CODE, FROM, TO);
            date(fixed, FROM);
            date(fixed, TO);
            return fixed;
        }, (tenant, parameters) -> {
            List<List<Object>> rows = new ArrayList<>();
            String cursor = null;
            LedgerReports.GeneralLedger page;
            do {
                page = reports.generalLedger(tenant, parameters.get(ACCOUNT_CODE), date(parameters, FROM),
                        date(parameters, TO), cursor, LedgerReportService.MAX_PAGE);
                if (cursor == null) {
                    rows.add(balanceRow(page, "Opening balance", page.openingBalanceMinor()));
                }
                addLines(rows, page);
                cursor = page.nextCursor();
            } while (cursor != null);
            rows.add(balanceRow(page, "Closing balance", page.closingBalanceMinor()));
            return new ReportTable(LEDGER_COLUMNS, rows);
        });
    }

    @Bean
    ReportDefinition cashBookExport() {
        return book("CASH_BOOK", "Cash book", "CASH");
    }

    @Bean
    ReportDefinition bankBookExport() {
        return book("BANK_BOOK", "Bank book", "BANK");
    }

    @Bean
    ReportDefinition dayBookExport() {
        return new Export("DAY_BOOK", "Day book", STATEMENT_READERS, given -> {
            Map<String, String> fixed = only(given, DATE);
            date(fixed, DATE);
            return fixed;
        }, (tenant, parameters) -> dayBook(reports.dayBook(tenant, date(parameters, DATE))));
    }

    @Bean
    ReportDefinition tdsPayableExport() {
        return new Export("TDS_PAYABLE", "TDS payable", TAX_READERS, LedgerReportExports::range,
                (tenant, parameters) -> tdsPayable(
                        reports.tdsPayable(tenant, date(parameters, FROM), date(parameters, TO))));
    }

    @Bean
    ReportDefinition gstSummaryExport() {
        return new Export("GST_SUMMARY", "GST summary", TAX_READERS, LedgerReportExports::range,
                (tenant, parameters) -> gstSummary(
                        reports.gstSummary(tenant, date(parameters, FROM), date(parameters, TO))));
    }

    private ReportDefinition book(String type, String title, String book) {
        return new Export(type, title, STATEMENT_READERS, LedgerReportExports::range, (tenant, parameters) -> {
            List<List<Object>> rows = new ArrayList<>();
            for (LedgerReports.GeneralLedger account : reports.book(tenant, book, date(parameters, FROM),
                    date(parameters, TO)).accounts()) {
                rows.add(balanceRow(account, "Opening balance", account.openingBalanceMinor()));
                addLines(rows, account);
                rows.add(balanceRow(account, "Closing balance", account.closingBalanceMinor()));
            }
            return new ReportTable(LEDGER_COLUMNS, rows);
        });
    }

    private static ReportTable trialBalance(TrialBalance balance) {
        List<List<Object>> rows = balance.accounts().stream()
                .map(account -> row(account.code(), account.name(), account.type().name(), account.debitMinor(),
                        account.creditMinor(), account.balanceMinor()))
                .collect(Collectors.toCollection(ArrayList::new));
        rows.add(row(TOTAL, null, null, balance.totalDebitMinor(), balance.totalCreditMinor(), null));
        return new ReportTable(List.of(CODE, NAME, TYPE, DEBIT, CREDIT, "Balance (paise)"), rows);
    }

    private static ReportTable yearTrialBalance(LedgerReports.YearTrialBalance balance) {
        List<List<Object>> rows = balance.accounts().stream()
                .map(account -> row(account.code(), account.name(), account.type(), account.openingBalanceMinor(),
                        account.debitMinor(), account.creditMinor(), account.closingBalanceMinor()))
                .collect(Collectors.toCollection(ArrayList::new));
        rows.add(row(TOTAL, null, null, null, balance.totalDebitMinor(), balance.totalCreditMinor(), null));
        return new ReportTable(List.of(CODE, NAME, TYPE, OPENING, DEBIT, CREDIT, CLOSING), rows);
    }

    private static ReportTable incomeAndExpenditure(ProfitAndLoss statement) {
        List<List<Object>> rows = new ArrayList<>();
        statement.income().forEach(account -> rows.add(row("Income", account.code(), account.name(), account.balanceMinor())));
        rows.add(row("Total income", null, null, statement.totalIncomeMinor()));
        statement.expenses().forEach(account -> rows.add(row("Expenditure", account.code(), account.name(),
                account.balanceMinor())));
        rows.add(row("Total expenditure", null, null, statement.totalExpensesMinor()));
        rows.add(row("Surplus", null, null, statement.surplusMinor()));
        return new ReportTable(List.of(SECTION, CODE, NAME, "Amount (paise)"), rows);
    }

    private static ReportTable balanceSheet(BalanceSheet sheet) {
        List<List<Object>> rows = new ArrayList<>();
        addSection(rows, "Assets", sheet.assets());
        rows.add(row("Total assets", null, null, null, null, sheet.totalAssetsMinor()));
        addSection(rows, "Liabilities", sheet.liabilities());
        rows.add(row("Total liabilities", null, null, null, null, sheet.totalLiabilitiesMinor()));
        addSection(rows, "Equity", sheet.equity());
        rows.add(row("Total equity", null, null, null, null, sheet.totalEquityMinor()));
        rows.add(row("Total liabilities and equity", null, null, null, null, sheet.totalLiabilitiesAndEquityMinor()));
        return new ReportTable(List.of(SECTION, CODE, NAME, OPENING, "Movement (paise)", CLOSING), rows);
    }

    private static void addSection(List<List<Object>> rows, String section, List<BalanceSheetLine> lines) {
        for (BalanceSheetLine line : lines) {
            rows.add(row(section, line.code(), line.name(), line.openingBalanceMinor(), line.movementMinor(),
                    line.closingBalanceMinor()));
        }
    }

    private static ReportTable dayBook(LedgerReports.DayBook book) {
        List<List<Object>> rows = new ArrayList<>();
        for (LedgerReports.DayJournal journal : book.journals()) {
            for (LedgerReports.DayLine line : journal.lines()) {
                rows.add(row(journal.transactionId(), journal.description(), journal.sourceType(), journal.postedAt(),
                        line.accountCode(), line.accountName(), line.debitMinor(), line.creditMinor(), line.memo()));
            }
        }
        rows.add(row(TOTAL, null, null, null, null, null, book.totalDebitMinor(), book.totalCreditMinor(), null));
        return new ReportTable(List.of("Transaction", "Description", "Source", "Posted at", CODE, NAME, DEBIT, CREDIT,
                "Memo"), rows);
    }

    private static ReportTable tdsPayable(LedgerReports.TdsPayable payable) {
        List<List<Object>> rows = payable.lines().stream()
                .map(line -> row(line.section(), line.vendorName(), line.pan(), line.payoutCount(),
                        line.baseAmountMinor(), line.tdsWithheldMinor()))
                .collect(Collectors.toCollection(ArrayList::new));
        rows.add(row(TOTAL, null, null, null, null, payable.totalTdsWithheldMinor()));
        return new ReportTable(List.of(SECTION, "Vendor", "PAN", "Payouts", "Base amount (paise)",
                "TDS withheld (paise)"), rows);
    }

    private static ReportTable gstSummary(LedgerReports.GstSummary summary) {
        List<List<Object>> rows = summary.months().stream()
                .map(month -> row(month.month(), month.outputTaxMinor(), month.inputTaxMinor(), month.netPayableMinor()))
                .collect(Collectors.toCollection(ArrayList::new));
        rows.add(row(TOTAL, summary.totalOutputTaxMinor(), summary.totalInputTaxMinor(), summary.netPayableMinor()));
        return new ReportTable(List.of("Month", "Output tax (paise)", "Input tax (paise)", "Net payable (paise)"), rows);
    }

    private static void addLines(List<List<Object>> rows, LedgerReports.GeneralLedger ledger) {
        for (LedgerReports.LedgerLine line : ledger.lines()) {
            rows.add(row(ledger.account().code(), ledger.account().name(), line.date(), line.transactionId(),
                    line.description(), line.memo(), line.debitMinor(), line.creditMinor(), line.runningBalanceMinor()));
        }
    }

    private static List<Object> balanceRow(LedgerReports.GeneralLedger ledger, String label, Object balance) {
        return row(ledger.account().code(), ledger.account().name(), null, null, label, null, null, null, balance);
    }

    /** A row that may hold empty cells. */
    private static List<Object> row(Object... cells) {
        return new ArrayList<>(Arrays.asList(cells));
    }

    private static Map<String, String> range(Map<String, String> given) {
        Map<String, String> fixed = only(given, FROM, TO);
        if (date(fixed, FROM).isAfter(date(fixed, TO))) {
            throw invalid("from must be on or before to");
        }
        return fixed;
    }

    /** Exactly the named parameters, each present and not blank. */
    private static Map<String, String> only(Map<String, String> given, String... names) {
        Map<String, String> fixed = new LinkedHashMap<>();
        for (String name : names) {
            String value = given.get(name);
            if (value == null || value.isBlank()) {
                throw invalid(name + " is required");
            }
            fixed.put(name, value.strip());
        }
        if (given.size() != names.length) {
            throw invalid("This report takes only: " + String.join(", ", names));
        }
        return fixed;
    }

    private static LocalDate date(Map<String, String> parameters, String name) {
        try {
            return LocalDate.parse(parameters.get(name));
        } catch (DateTimeParseException _) {
            throw invalid(name + " must be a date such as 2026-04-01");
        }
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }

    /** One report: its name, roles, parameter check and reader. */
    private record Export(String type, String title, Set<Role> roles,
                          java.util.function.UnaryOperator<Map<String, String>> check,
                          BiFunction<UUID, Map<String, String>, ReportTable> reader) implements ReportDefinition {

        @Override
        public Map<String, String> parameters(Map<String, String> given) {
            return check.apply(given);
        }

        @Override
        public ReportTable produce(UUID tenantId, Map<String, String> parameters) {
            return reader.apply(tenantId, parameters);
        }
    }
}
