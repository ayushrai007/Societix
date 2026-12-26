package com.societix.assets.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** SOC-261: the recurrence rule of a maintenance schedule. */
class RecurrenceTest {

    private static final LocalDate START = LocalDate.of(2027, 1, 31);

    private static List<LocalDate> dates(String rule, LocalDate start, String from, String to) {
        return Recurrence.parse(rule).occurrences(start, LocalDate.parse(from), LocalDate.parse(to));
    }

    @Test
    void aDailyRuleFallsOnEveryNthDayFromTheStart() {
        assertThat(dates("FREQ=DAILY;INTERVAL=3", START, "2027-01-25", "2027-02-08"))
                .containsExactly(START, LocalDate.of(2027, 2, 3), LocalDate.of(2027, 2, 6));
    }

    @Test
    void aWeeklyRuleFallsOnTheStartWeekdayOrTheNamedDays() {
        // 31 January 2027 is a Sunday.
        assertThat(dates("FREQ=WEEKLY", START, "2027-02-01", "2027-02-14"))
                .containsExactly(LocalDate.of(2027, 2, 7), LocalDate.of(2027, 2, 14));
        // Every second week, counted in Monday-to-Sunday weeks from the start's week.
        assertThat(dates("freq=weekly;interval=2;byday=mo,th", LocalDate.of(2027, 2, 1), "2027-02-01", "2027-02-21"))
                .containsExactly(LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 4), LocalDate.of(2027, 2, 15),
                        LocalDate.of(2027, 2, 18));
    }

    @Test
    void aMonthlyRuleFallsOnTheLastDayWhenTheMonthIsShort() {
        assertThat(dates("FREQ=MONTHLY", START, "2027-01-01", "2027-04-30"))
                .containsExactly(START, LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31), LocalDate.of(2027, 4, 30));
        assertThat(dates("FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=1", LocalDate.of(2027, 1, 15), "2027-01-01", "2027-07-31"))
                .containsExactly(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 7, 1));
        assertThat(dates("FREQ=MONTHLY;BYMONTHDAY=-1", START, "2028-02-01", "2028-02-29"))
                .containsExactly(LocalDate.of(2028, 2, 29));
    }

    @Test
    void aYearlyRuleFallsOnTheStartDateAndMovesTheLeapDayBack() {
        LocalDate leapDay = LocalDate.of(2028, 2, 29);
        assertThat(dates("FREQ=YEARLY", leapDay, "2028-01-01", "2030-12-31"))
                .containsExactly(leapDay, LocalDate.of(2029, 2, 28), LocalDate.of(2030, 2, 28));
        assertThat(dates("FREQ=YEARLY;INTERVAL=2", START, "2027-01-01", "2029-12-31"))
                .containsExactly(START, LocalDate.of(2029, 1, 31));
    }

    @Test
    void nothingFallsBeforeTheStart() {
        assertThat(dates("FREQ=DAILY", START, "2027-01-01", "2027-01-30")).isEmpty();
    }

    @Test
    void aRuleIsStoredInOneSpelling() {
        assertThat(Recurrence.parse(" freq=weekly ; byday=th,mo ").text()).isEqualTo("FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,TH");
        assertThat(Recurrence.parse("FREQ=MONTHLY;BYMONTHDAY=-1;INTERVAL=6").text())
                .isEqualTo("FREQ=MONTHLY;INTERVAL=6;BYMONTHDAY=-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "MONTHLY", "FREQ=HOURLY", "INTERVAL=2", "FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;INTERVAL=x",
            "FREQ=DAILY;COUNT=5", "FREQ=DAILY;UNTIL=20270101", "FREQ=DAILY;BYDAY=MO", "FREQ=WEEKLY;BYDAY=XX",
            "FREQ=WEEKLY;BYMONTHDAY=3", "FREQ=MONTHLY;BYMONTHDAY=32", "FREQ=MONTHLY;BYMONTHDAY=-2",
            "FREQ=DAILY;FREQ=WEEKLY", "FREQ="})
    void aRuleOutsideTheSupportedSubsetIsRefused(String rule) {
        assertThatThrownBy(() -> Recurrence.parse(rule)).isInstanceOf(IllegalArgumentException.class);
    }
}
