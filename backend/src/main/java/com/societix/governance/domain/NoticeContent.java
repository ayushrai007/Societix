package com.societix.governance.domain;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The text of a meeting notice. It carries only meeting facts (type, title, date, venue, agenda), never
 * resident data, because it is stored in the outbox and the resident inbox.
 */
public record NoticeContent(String title, String body) {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEEE, d MMMM uuuu", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    public static NoticeContent of(Meeting meeting, Instant issuedAt, int requiredNoticeDays) {
        ZonedDateTime at = meeting.scheduledAt().atZone(NoticePeriod.SOCIETY_ZONE);
        String type = meeting.type().displayName();
        String title = "Notice of " + type + ": " + meeting.title();
        String body = """
                Notice is hereby given that the %s of the society will be held on %s at %s IST.

                Venue: %s

                Agenda:
                %s

                Issued on %s, giving at least %d clear days' notice.
                """.formatted(
                        type,
                        DATE.format(at),
                        TIME.format(at),
                        meeting.venue(),
                        meeting.agenda(),
                        DATE.format(issuedAt.atZone(NoticePeriod.SOCIETY_ZONE)),
                        requiredNoticeDays)
                .strip();
        return new NoticeContent(title, body);
    }
}
