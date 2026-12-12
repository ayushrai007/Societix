package com.societix.governance.domain;

import java.time.LocalDate;

/**
 * The meeting is too soon for the society's notice period (422). Nothing is scheduled or sent.
 */
public class NoticePeriodViolationException extends RuntimeException {

    private final int requiredNoticeDays;
    private final LocalDate earliestMeetingDate;

    public NoticePeriodViolationException(int requiredNoticeDays, LocalDate earliestMeetingDate) {
        super("The meeting must be at least " + requiredNoticeDays
                + " clear days after the notice is issued; the earliest allowed meeting date is "
                + earliestMeetingDate + " (IST)");
        this.requiredNoticeDays = requiredNoticeDays;
        this.earliestMeetingDate = earliestMeetingDate;
    }

    public int requiredNoticeDays() {
        return requiredNoticeDays;
    }

    public LocalDate earliestMeetingDate() {
        return earliestMeetingDate;
    }
}
