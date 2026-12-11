package com.societix.governance.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * The statutory notice-period rule for general meetings (SOC-160, FR-2.1).
 *
 * <p>FR-2.1 in {@code docs/archive/modules/module-2-governance-agm.md} names 14- and 21-day notice
 * periods, set by each state's co-operative act and the society's bylaws. Societix therefore stores
 * the period per society and defaults to {@link #DEFAULT_MINIMUM_NOTICE_DAYS}, the lower of the two
 * documented values; a society whose rules require more (for example 21 days) must set it.
 *
 * <p>Days are counted as <em>clear days</em> on the society's calendar: neither the day the notice is
 * issued nor the day of the meeting counts. This is the stricter of the two common readings, so a
 * notice that passes it also passes a plain "N days before" reading. Calendar days use
 * {@link #SOCIETY_ZONE} because every Societix society is in India.
 */
public final class NoticePeriod {

    /** The lower of the 14/21-day statutory periods documented in FR-2.1. */
    public static final int DEFAULT_MINIMUM_NOTICE_DAYS = 14;

    public static final int MIN_NOTICE_DAYS = 1;
    public static final int MAX_NOTICE_DAYS = 365;

    /** Indian Standard Time: the calendar a society's notice days are counted on. */
    public static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");

    private NoticePeriod() {}

    /** Whole calendar days strictly between the issue day and the meeting day. */
    public static long clearDays(Instant issuedAt, Instant meetingAt) {
        return ChronoUnit.DAYS.between(societyDate(issuedAt), societyDate(meetingAt)) - 1;
    }

    /** Whether a notice issued at {@code issuedAt} gives {@code requiredDays} clear days' notice. */
    public static boolean isSatisfied(Instant issuedAt, Instant meetingAt, int requiredDays) {
        requireValidDays(requiredDays);
        return meetingAt.isAfter(issuedAt) && clearDays(issuedAt, meetingAt) >= requiredDays;
    }

    /** The first meeting date a notice issued at {@code issuedAt} may give notice of. */
    public static LocalDate earliestMeetingDate(Instant issuedAt, int requiredDays) {
        requireValidDays(requiredDays);
        return societyDate(issuedAt).plusDays(requiredDays + 1L);
    }

    public static void requireValidDays(int days) {
        if (days < MIN_NOTICE_DAYS || days > MAX_NOTICE_DAYS) {
            throw new IllegalArgumentException(
                    "notice period must be between " + MIN_NOTICE_DAYS + " and " + MAX_NOTICE_DAYS + " days");
        }
    }

    private static LocalDate societyDate(Instant instant) {
        return instant.atZone(SOCIETY_ZONE).toLocalDate();
    }
}
