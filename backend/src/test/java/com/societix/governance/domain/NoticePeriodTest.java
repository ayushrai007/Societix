package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

/** SOC-160 AC1 unit coverage: the notice-period rule counts clear days on the IST calendar. */
class NoticePeriodTest {

    @Test
    void defaultIsTheLowerDocumentedStatutoryPeriod() {
        assertThat(NoticePeriod.DEFAULT_MINIMUM_NOTICE_DAYS).isEqualTo(14);
        assertThat(NoticePolicy.defaultPolicy().minimumNoticeDays()).isEqualTo(14);
        assertThat(NoticePolicy.defaultPolicy().defaulted()).isTrue();
    }

    @Test
    void neitherTheIssueDayNorTheMeetingDayCounts() {
        Instant issued = ist("2026-12-01T10:00");

        assertThat(NoticePeriod.clearDays(issued, ist("2026-12-16T10:00"))).isEqualTo(14);
        assertThat(NoticePeriod.isSatisfied(issued, ist("2026-12-16T09:00"), 14)).isTrue();
        // Exactly 14 x 24 hours later is only 13 clear days, so it is rejected.
        assertThat(NoticePeriod.isSatisfied(issued, ist("2026-12-15T23:59"), 14)).isFalse();
        assertThat(NoticePeriod.earliestMeetingDate(issued, 14)).isEqualTo(LocalDate.parse("2026-12-16"));
        assertThat(NoticePeriod.earliestMeetingDate(issued, 21)).isEqualTo(LocalDate.parse("2026-12-23"));
    }

    @Test
    void daysAreCountedOnTheIndianCalendarNotUtc() {
        // 20:00 UTC on 1 December is already 2 December in India.
        Instant issued = Instant.parse("2026-12-01T20:00:00Z");
        Instant meeting = Instant.parse("2026-12-16T10:00:00Z");

        assertThat(NoticePeriod.clearDays(issued, meeting)).isEqualTo(13);
        assertThat(NoticePeriod.isSatisfied(issued, meeting, 14)).isFalse();
        assertThat(NoticePeriod.isSatisfied(issued, Instant.parse("2026-12-17T04:00:00Z"), 14)).isTrue();
    }

    @Test
    void aMeetingInThePastNeverSatisfiesThePeriod() {
        Instant issued = ist("2026-12-01T10:00");

        assertThat(NoticePeriod.isSatisfied(issued, ist("2026-11-01T10:00"), 1)).isFalse();
        assertThat(NoticePeriod.isSatisfied(issued, ist("2026-12-01T18:00"), 1)).isFalse();
    }

    @Test
    void periodMustBeBetweenOneAndThreeHundredSixtyFiveDays() {
        Instant issued = ist("2026-12-01T10:00");

        assertThatThrownBy(() -> NoticePeriod.isSatisfied(issued, ist("2027-12-01T10:00"), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NoticePeriod.requireValidDays(366)).isInstanceOf(IllegalArgumentException.class);
        NoticePeriod.requireValidDays(1);
        NoticePeriod.requireValidDays(365);
    }

    private static Instant ist(String localDateTime) {
        return OffsetDateTime.parse(localDateTime + "+05:30").toInstant();
    }
}
