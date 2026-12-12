package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.platform.notification.WhatsAppTemplateText;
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

    @Test
    void whatsAppSummaryIsOneLineWithTypeDateTimeAndPointerToTheFullNotice() {
        NoticeContent content = NoticeContent.of(
                meeting("AGM 2027", "1. Adopt accounts\n\t2. Elect committee"), Instant.parse("2026-12-20T04:30:00Z"), 21);

        assertThat(content.summary())
                .isEqualTo("Annual General Meeting on Sunday, 10 January 2027 at 10:00 AM IST: AGM 2027. "
                        + "Read the full notice, venue and agenda in the Societix app under Notices.")
                .doesNotContain("\n", "\t", "Elect committee");
        assertThat(content.body()).contains("2. Elect committee");
    }

    @Test
    void longTitleIsCutSoTheSummaryStaysWithinTheCapAndKeepsThePointer() {
        NoticeContent content = NoticeContent.of(
                meeting("Very long\ttitle ".repeat(40), "Agenda"), Instant.parse("2026-12-20T04:30:00Z"), 21);

        assertThat(content.summary().codePointCount(0, content.summary().length()))
                .isLessThanOrEqualTo(WhatsAppTemplateText.BODY_MAX_CHARS);
        assertThat(content.summary())
                .startsWith("Annual General Meeting on Sunday, 10 January 2027 at 10:00 AM IST: Very long title")
                .endsWith("Read the full notice, venue and agenda in the Societix app under Notices.")
                .doesNotContain("\t");
    }

    private static Meeting meeting(String title, String agenda) {
        return new Meeting(
                UUID.randomUUID(),
                UUID.randomUUID(),
                MeetingType.AGM,
                title,
                agenda,
                "Clubhouse",
                Instant.parse("2027-01-10T04:30:00Z"),
                14,
                UUID.randomUUID(),
                "key",
                Instant.parse("2026-12-01T04:30:00Z"));
    }
}
