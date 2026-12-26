package com.societix.treasury.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.platform.society.domain.AccountingPeriodMode;
import com.societix.treasury.posting.EarlierPeriods;
import com.societix.treasury.posting.EarlierPeriods.Planned;
import com.societix.treasury.posting.PeriodRange;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class EarlierPeriodPlannerTest {

    private static final LocalDate EARLIEST = LocalDate.of(2026, 4, 1);

    private static EarlierPeriods plan(LocalDate first, AccountingPeriodMode mode, List<PeriodRange> manual) {
        return EarlierPeriodPlanner.plan(first, EARLIEST, year -> mode, manual);
    }

    /** Every period follows the one before it, stays inside one financial year, and the last joins up. */
    private static void assertTiles(List<Planned> periods, LocalDate from, LocalDate to) {
        assertThat(periods.getFirst().startsOn()).isEqualTo(from);
        assertThat(periods.getLast().endsOn()).isEqualTo(to);
        for (int i = 0; i < periods.size(); i++) {
            Planned period = periods.get(i);
            assertThat(AccountingCalendar.withinOneFinancialYear(period.startsOn(), period.endsOn())).isTrue();
            if (i > 0) {
                assertThat(period.startsOn()).isEqualTo(periods.get(i - 1).endsOn().plusDays(1));
            }
        }
    }

    @Test
    void monthlyYearsStartOnTheFirstAprilOfTheFirstDatesYearAndEndTheDayBeforeTheEarliestPeriod() {
        EarlierPeriods plan = plan(LocalDate.of(2024, 11, 15), AccountingPeriodMode.MONTHLY, List.of());

        assertThat(plan.problem()).isNull();
        assertThat(plan.periods()).hasSize(24);
        assertTiles(plan.periods(), LocalDate.of(2024, 4, 1), LocalDate.of(2026, 3, 31));
        assertThat(plan.periods().get(10)).isEqualTo(
                new Planned(LocalDate.of(2025, 2, 1), LocalDate.of(2025, 2, 28), "MONTHLY"));
    }

    @Test
    void annualYearsAreOnePeriodEach() {
        EarlierPeriods plan = plan(LocalDate.of(2025, 3, 31), AccountingPeriodMode.ANNUAL, List.of());

        assertThat(plan.periods()).containsExactly(
                new Planned(LocalDate.of(2024, 4, 1), LocalDate.of(2025, 3, 31), "ANNUAL"),
                new Planned(LocalDate.of(2025, 4, 1), LocalDate.of(2026, 3, 31), "ANNUAL"));
    }

    @Test
    void manualYearsTakeTheListedRangesWhichMustCoverThemWithoutAGapOrOverlap() {
        List<PeriodRange> ranges = List.of(
                new PeriodRange(LocalDate.of(2025, 4, 1), LocalDate.of(2025, 9, 30)),
                new PeriodRange(LocalDate.of(2025, 10, 1), LocalDate.of(2026, 3, 31)));
        EarlierPeriods plan = plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MANUAL, ranges);
        assertThat(plan.problem()).isNull();
        assertTiles(plan.periods(), LocalDate.of(2025, 4, 1), LocalDate.of(2026, 3, 31));
        assertThat(plan.periods()).extracting(Planned::mode).containsOnly("MANUAL");

        assertThat(plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MANUAL, List.of(
                new PeriodRange(LocalDate.of(2025, 4, 1), LocalDate.of(2025, 9, 30)),
                new PeriodRange(LocalDate.of(2025, 10, 2), LocalDate.of(2026, 3, 31)))).problem())
                .contains("must start on 2025-10-01");
        assertThat(plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MANUAL, ranges.subList(0, 1)).problem())
                .contains("cover 2025-10-01 to 2026-03-31");
        assertThat(plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MANUAL, List.of()).problem())
                .contains("list manual periods");
        assertThat(plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MANUAL, List.of(
                ranges.get(0), ranges.get(1),
                new PeriodRange(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30)))).problem())
                .contains("outside the earlier financial years");
    }

    @Test
    void rangesForAGeneratedYearAndAnEarliestPeriodOffTheModesBoundaryAreProblems() {
        assertThat(plan(LocalDate.of(2025, 6, 1), AccountingPeriodMode.MONTHLY, List.of(
                new PeriodRange(LocalDate.of(2025, 4, 1), LocalDate.of(2026, 3, 31)))).problem())
                .contains("cannot be listed");
        EarlierPeriods offBoundary = EarlierPeriodPlanner.plan(
                LocalDate.of(2025, 6, 1), LocalDate.of(2025, 7, 15), year -> AccountingPeriodMode.MONTHLY, List.of());
        assertThat(offBoundary.problem()).contains("cannot join up");
        assertThat(offBoundary.periods()).isEmpty();
    }

    @Test
    void nothingIsNeededWhenTheFirstDateIsInsideTheExistingPeriods() {
        assertThat(plan(EARLIEST, AccountingPeriodMode.MONTHLY, List.of()).periods()).isEmpty();
        assertThat(plan(null, AccountingPeriodMode.MONTHLY, List.of()).problem()).isNull();
        assertThat(plan(EARLIEST.plusDays(3), AccountingPeriodMode.MANUAL,
                List.of(new PeriodRange(EARLIEST, EARLIEST))).problem()).contains("needs no earlier");
        assertThat(EarlierPeriodPlanner.plan(EARLIEST, null, year -> AccountingPeriodMode.MANUAL, List.of()).problem())
                .contains("no accounting period yet");
        assertThat(plan(LocalDate.of(1901, 4, 1), AccountingPeriodMode.MONTHLY, List.of()).problem())
                .contains("more than 50");
    }

    @Test
    void eachYearUsesItsOwnMode() {
        EarlierPeriods plan = EarlierPeriodPlanner.plan(LocalDate.of(2024, 4, 1), EARLIEST,
                year -> year.getYear() == 2024 ? AccountingPeriodMode.ANNUAL : AccountingPeriodMode.MONTHLY,
                List.of());
        assertThat(plan.periods()).hasSize(13);
        assertThat(plan.periods().getFirst().mode()).isEqualTo("ANNUAL");
        assertTiles(plan.periods(), LocalDate.of(2024, 4, 1), LocalDate.of(2026, 3, 31));
    }
}
