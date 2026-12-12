package com.societix.governance.domain;

import com.societix.platform.notification.WhatsAppTemplateText;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The text of a meeting notice. It carries only meeting facts (type, title, date, venue, agenda), never
 * resident data, because it is stored in the outbox and the resident inbox.
 *
 * <p>{@code summary} is the single-line version sent on WhatsApp (and SMS): meeting type, date and time
 * in IST, and a pointer to the full notice in the Societix app. It has no newlines or tabs and fits
 * {@link WhatsAppTemplateText#BODY_MAX_CHARS}. The full {@code body} stays in-app and in the stored notice.
 */
public record NoticeContent(String title, String body, String summary) {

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
        return new NoticeContent(title, body, summary(type, at, meeting.title()));
    }

    /**
     * The single-line notice summary. The meeting title is cut first, so the type, date, time and the
     * pointer to the full notice always fit within {@link WhatsAppTemplateText#BODY_MAX_CHARS}.
     */
    static String summary(String type, ZonedDateTime at, String meetingTitle) {
        String lead = "%s on %s at %s IST: ".formatted(type, DATE.format(at), TIME.format(at));
        String pointer = ". Read the full notice, venue and agenda in the Societix app under Notices.";
        int titleBudget = WhatsAppTemplateText.BODY_MAX_CHARS - lead.length() - pointer.length();
        String shortTitle = WhatsAppTemplateText.parameter(meetingTitle, titleBudget);
        return WhatsAppTemplateText.body(lead + shortTitle + pointer);
    }
}
