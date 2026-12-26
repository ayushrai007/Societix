package com.societix.assets.internal;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * How often a maintenance schedule falls due: a small subset of the RFC 5545 recurrence rule.
 *
 * <ul>
 *   <li>{@code FREQ} is {@code DAILY}, {@code WEEKLY}, {@code MONTHLY} or {@code YEARLY} (required).
 *   <li>{@code INTERVAL} is 1 to 366 (default 1): every second week, every third month.
 *   <li>{@code BYDAY} is for {@code WEEKLY} only: {@code MO,TH}. Without it, the weekday of the start date.
 *   <li>{@code BYMONTHDAY} is for {@code MONTHLY} only: 1 to 31, or -1 for the last day. Without it, the
 *       day of the start date.
 * </ul>
 *
 * <p>Unlike RFC 5545, a day a month does not have falls on the month's last day: the 31st falls on
 * 30 April and 29 February falls on 28 February in a common year. A service is late, never skipped.
 * {@code COUNT}, {@code UNTIL} and every other part are refused.
 */
record Recurrence(Frequency frequency, int interval, Set<DayOfWeek> weekdays, Integer monthDay) {

    enum Frequency { DAILY, WEEKLY, MONTHLY, YEARLY }

    private static final Map<String, DayOfWeek> DAYS = Map.of("MO", DayOfWeek.MONDAY, "TU", DayOfWeek.TUESDAY,
            "WE", DayOfWeek.WEDNESDAY, "TH", DayOfWeek.THURSDAY, "FR", DayOfWeek.FRIDAY, "SA", DayOfWeek.SATURDAY,
            "SU", DayOfWeek.SUNDAY);

    /** Reads a rule such as {@code FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=1}. */
    static Recurrence parse(String rule) {
        Map<String, String> parts = new HashMap<>();
        for (String part : rule.strip().toUpperCase(Locale.ROOT).split(";")) {
            int equals = part.indexOf('=');
            if (equals <= 0 || equals == part.length() - 1 || parts.put(part.substring(0, equals).strip(),
                    part.substring(equals + 1).strip()) != null) {
                throw new IllegalArgumentException("rrule must be NAME=VALUE parts separated by ';', each name once");
            }
        }
        Frequency frequency = frequency(parts.remove("FREQ"));
        int interval = number(parts.remove("INTERVAL"), 1, 366, 1, "INTERVAL");
        Set<DayOfWeek> weekdays = weekdays(parts.remove("BYDAY"));
        Integer monthDay = monthDay(parts.remove("BYMONTHDAY"));
        if (!parts.isEmpty()) {
            throw new IllegalArgumentException("rrule supports FREQ, INTERVAL, BYDAY and BYMONTHDAY only");
        }
        if (!weekdays.isEmpty() && frequency != Frequency.WEEKLY) {
            throw new IllegalArgumentException("BYDAY is for FREQ=WEEKLY only");
        }
        if (monthDay != null && frequency != Frequency.MONTHLY) {
            throw new IllegalArgumentException("BYMONTHDAY is for FREQ=MONTHLY only");
        }
        return new Recurrence(frequency, interval, weekdays, monthDay);
    }

    /** The rule in one fixed spelling, as it is stored. */
    String text() {
        StringJoiner text = new StringJoiner(";").add("FREQ=" + frequency).add("INTERVAL=" + interval);
        if (!weekdays.isEmpty()) {
            StringJoiner days = new StringJoiner(",");
            DAYS.entrySet().stream().filter(day -> weekdays.contains(day.getValue()))
                    .sorted(Map.Entry.comparingByValue()).forEach(day -> days.add(day.getKey()));
            text.add("BYDAY=" + days);
        }
        if (monthDay != null) {
            text.add("BYMONTHDAY=" + monthDay);
        }
        return text.toString();
    }

    /** The dates the rule falls on from {@code from} to {@code to}, both included, never before {@code start}. */
    List<LocalDate> occurrences(LocalDate start, LocalDate from, LocalDate to) {
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate date = from.isBefore(start) ? start : from; !date.isAfter(to); date = date.plusDays(1)) {
            if (fallsOn(start, date)) {
                dates.add(date);
            }
        }
        return dates;
    }

    private boolean fallsOn(LocalDate start, LocalDate date) {
        return switch (frequency) {
            case DAILY -> ChronoUnit.DAYS.between(start, date) % interval == 0;
            case WEEKLY -> {
                LocalDate firstWeek = start.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                LocalDate thisWeek = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                boolean day = weekdays.isEmpty() ? date.getDayOfWeek().equals(start.getDayOfWeek())
                        : weekdays.contains(date.getDayOfWeek());
                yield day && ChronoUnit.WEEKS.between(firstWeek, thisWeek) % interval == 0;
            }
            case MONTHLY -> ChronoUnit.MONTHS.between(YearMonth.from(start), YearMonth.from(date)) % interval == 0
                    && date.getDayOfMonth() == dayIn(YearMonth.from(date),
                            monthDay == null ? start.getDayOfMonth() : monthDay);
            case YEARLY -> (date.getYear() - start.getYear()) % interval == 0 && date.getMonth().equals(start.getMonth())
                    && date.getDayOfMonth() == dayIn(YearMonth.from(date), start.getDayOfMonth());
        };
    }

    /** The wanted day of a month, or its last day when the month is shorter or the last day is asked for. */
    private static int dayIn(YearMonth month, int wanted) {
        return wanted < 0 ? month.lengthOfMonth() : Math.min(wanted, month.lengthOfMonth());
    }

    private static Frequency frequency(String value) {
        try {
            return Frequency.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException _) {
            throw new IllegalArgumentException("rrule needs FREQ=DAILY, WEEKLY, MONTHLY or YEARLY");
        }
    }

    private static Set<DayOfWeek> weekdays(String value) {
        Set<DayOfWeek> weekdays = EnumSet.noneOf(DayOfWeek.class);
        if (value != null) {
            for (String day : value.split(",")) {
                DayOfWeek weekday = DAYS.get(day.strip());
                if (weekday == null) {
                    throw new IllegalArgumentException("BYDAY takes MO, TU, WE, TH, FR, SA or SU, separated by commas");
                }
                weekdays.add(weekday);
            }
        }
        return weekdays;
    }

    private static Integer monthDay(String value) {
        if (value == null) {
            return null;
        }
        return Integer.valueOf("-1".equals(value) ? -1 : number(value, 1, 31, 0, "BYMONTHDAY"));
    }

    private static int number(String value, int least, int most, int fallback, String name) {
        if (value == null) {
            return fallback;
        }
        try {
            int number = Integer.parseInt(value);
            if (number >= least && number <= most) {
                return number;
            }
        } catch (NumberFormatException _) {
            // Reported below with the allowed range.
        }
        throw new IllegalArgumentException(name + " must be a whole number from " + least + " to " + most);
    }
}
