package com.societix.copilot.domain;

import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Picks at most one {@link QueryTemplate} and its parameters from a plain-English question, by fixed
 * word rules (SOC-181). It never asks a model and never produces SQL: the result is a template name
 * and string parameters that {@code CopilotQueryService} validates again before anything runs.
 *
 * <p>Periods follow the Indian financial year (1 April to 31 March). A question with no period reads
 * as "this financial year so far"; a balance question with no date reads as "today".
 */
public final class QuestionTemplateSelector {

    /** A template with the parameters to run it with, each in its {@link QueryParameter} form. */
    public record Choice(QueryTemplate template, Map<String, String> parameters) {
        public Choice {
            parameters = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        }
    }

    private static final Pattern ISO_DATE = Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
    private static final Pattern FINANCIAL_YEAR = Pattern.compile("\\b(?:fy\\s*)?(20\\d{2})\\s*[-/]\\s*(\\d{2}|20\\d{2})\\b");
    private static final Pattern MONTH_YEAR;

    static {
        List<String> names = new ArrayList<>();
        for (Month month : Month.values()) {
            names.add(month.getDisplayName(TextStyle.FULL, Locale.ENGLISH).toLowerCase(Locale.ROOT));
            names.add(month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).toLowerCase(Locale.ROOT));
        }
        names.add("sept");
        MONTH_YEAR = Pattern.compile("\\b(" + String.join("|", names) + ")\\.?\\s+(20\\d{2})\\b");
    }

    private QuestionTemplateSelector() {}

    /**
     * The template that answers {@code question}, or empty when no rule matches.
     *
     * @param today the society's local date, for "this month", "this financial year" and defaults
     */
    public static Optional<Choice> select(String question, LocalDate today) {
        if (question == null || question.isBlank()) {
            return Optional.empty();
        }
        String text = " " + question.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\-/ ]", " ") + " ";
        boolean balance = has(text, "balance", "balances");
        boolean income = has(text, "income", "incomes", "earned", "collected", "collection", "collections");
        boolean expense = has(text, "expense", "expenses", "expenditure", "expenditures", "spent", "spend",
                "spending");
        boolean monthly = has(text, "month", "months", "monthly", "month-wise", "monthwise");
        boolean totals = has(text, "total", "totals", "debit", "debits", "credit", "credits");
        boolean account = has(text, "account", "accounts", "ledger", "ledgers", "head", "heads");

        QueryTemplate template;
        if (balance) {
            template = QueryTemplate.ACCOUNT_BALANCES_AS_OF;
        } else if ((income || expense) && monthly) {
            template = QueryTemplate.MONTHLY_INCOME_AND_EXPENSE;
        } else if (totals && account) {
            template = QueryTemplate.ACCOUNT_TOTALS;
        } else if (income || expense) {
            template = QueryTemplate.MONTHLY_INCOME_AND_EXPENSE;
        } else {
            return Optional.empty();
        }

        Period period = period(text, today);
        Map<String, String> parameters = new LinkedHashMap<>();
        if (template == QueryTemplate.ACCOUNT_BALANCES_AS_OF) {
            parameters.put("asOf", period.to().toString());
            accountType(text).ifPresent(type -> parameters.put("accountType", type));
        } else {
            parameters.put("from", period.from().toString());
            parameters.put("to", period.to().toString());
        }
        return Optional.of(new Choice(template, parameters));
    }

    /** A closed date range; for a balance only {@code to} is used. */
    record Period(LocalDate from, LocalDate to) {}

    static Period period(String text, LocalDate today) {
        List<LocalDate> dates = new ArrayList<>();
        Matcher iso = ISO_DATE.matcher(text);
        while (iso.find()) {
            try {
                dates.add(LocalDate.of(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)),
                        Integer.parseInt(iso.group(3))));
            } catch (java.time.DateTimeException invalid) {
                // Not a real date: ignored, as any other word.
            }
        }
        if (dates.size() >= 2) {
            LocalDate a = dates.get(0);
            LocalDate b = dates.get(1);
            return a.isAfter(b) ? new Period(b, a) : new Period(a, b);
        }
        if (dates.size() == 1) {
            LocalDate date = dates.get(0);
            if (has(text, "since", "after")) {
                return new Period(date, today.isBefore(date) ? date : today);
            }
            return new Period(financialYearStart(date), date);
        }
        String withoutIso = ISO_DATE.matcher(text).replaceAll(" ");
        Matcher year = FINANCIAL_YEAR.matcher(withoutIso);
        if (year.find()) {
            int start = Integer.parseInt(year.group(1));
            String end = year.group(2);
            int endYear = end.length() == 2 ? (start / 100) * 100 + Integer.parseInt(end) : Integer.parseInt(end);
            if (endYear == start + 1) {
                return new Period(LocalDate.of(start, 4, 1), LocalDate.of(start + 1, 3, 31));
            }
        }
        Matcher monthYear = MONTH_YEAR.matcher(text);
        if (monthYear.find()) {
            Month month = month(monthYear.group(1));
            LocalDate first = LocalDate.of(Integer.parseInt(monthYear.group(2)), month, 1);
            return new Period(first, first.withDayOfMonth(first.lengthOfMonth()));
        }
        if (text.contains(" last month ") || text.contains(" previous month ")) {
            LocalDate first = today.withDayOfMonth(1).minusMonths(1);
            return new Period(first, first.withDayOfMonth(first.lengthOfMonth()));
        }
        if (text.contains(" this month ") || text.contains(" current month ")) {
            return new Period(today.withDayOfMonth(1), today);
        }
        LocalDate thisYear = financialYearStart(today);
        if (text.contains(" last financial year ") || text.contains(" previous financial year ")
                || text.contains(" last year ") || text.contains(" previous year ") || text.contains(" last fy ")) {
            return new Period(thisYear.minusYears(1), thisYear.minusDays(1));
        }
        return new Period(thisYear, today);
    }

    /** 1 April of the financial year that {@code date} falls in. */
    static LocalDate financialYearStart(LocalDate date) {
        int year = date.getMonthValue() >= 4 ? date.getYear() : date.getYear() - 1;
        return LocalDate.of(year, 4, 1);
    }

    private static Optional<String> accountType(String text) {
        List<String> types = new ArrayList<>();
        if (has(text, "asset", "assets")) {
            types.add("ASSET");
        }
        if (has(text, "liability", "liabilities")) {
            types.add("LIABILITY");
        }
        if (has(text, "equity")) {
            types.add("EQUITY");
        }
        if (has(text, "income", "incomes")) {
            types.add("INCOME");
        }
        if (has(text, "expense", "expenses", "expenditure")) {
            types.add("EXPENSE");
        }
        return types.size() == 1 ? Optional.of(types.get(0)) : Optional.empty();
    }

    private static Month month(String name) {
        String key = name.length() > 3 ? name.substring(0, 3) : name;
        for (Month month : Month.values()) {
            if (month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).toLowerCase(Locale.ROOT).equals(key)) {
                return month;
            }
        }
        throw new IllegalArgumentException("Not a month");
    }

    private static boolean has(String text, String... words) {
        for (String word : words) {
            if (text.contains(" " + word + " ")) {
                return true;
            }
        }
        return false;
    }
}
