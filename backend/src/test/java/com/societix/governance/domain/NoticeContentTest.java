package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class NoticeContentTest {

    @Test
    void noticeStatesTheMeetingInIndianTimeWithVenueAgendaAndPeriod() {
        Meeting meeting = new Meeting(
                UUID.randomUUID(),
                UUID.randomUUID(),
                MeetingType.AGM,
                "AGM 2027",
                "1. Adopt accounts",
                "Clubhouse",
                Instant.parse("2027-01-10T04:30:00Z"),
                14,
                UUID.randomUUID(),
                "key",
                Instant.parse("2026-12-01T04:30:00Z"));

        NoticeContent content = NoticeContent.of(meeting, Instant.parse("2026-12-20T04:30:00Z"), 21);

        assertThat(content.title()).isEqualTo("Notice of Annual General Meeting: AGM 2027");
        assertThat(content.body())
                .contains("Annual General Meeting of the society will be held on Sunday, 10 January 2027 at 10:00 AM IST")
                .contains("Venue: Clubhouse")
                .contains("1. Adopt accounts")
                .contains("Issued on Sunday, 20 December 2026, giving at least 21 clear days' notice.");
    }
}
