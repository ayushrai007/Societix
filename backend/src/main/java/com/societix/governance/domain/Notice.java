package com.societix.governance.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A general notice (SOC-166): a circular, an emergency notice or minutes, drafted and then published
 * once to an audience that is frozen at publication. {@code correctsNoticeId} marks a correction of
 * an earlier published notice, which goes to that notice's recipients.
 */
public record Notice(
        UUID id,
        Kind kind,
        Audience audience,
        String title,
        String bodyMarkdown,
        LocalDate expiresOn,
        Status status,
        long version,
        UUID correctsNoticeId,
        UUID createdByMembershipId,
        Instant createdAt,
        Instant updatedAt,
        UUID publishedByMembershipId,
        Instant publishedAt,
        Integer recipientCount) {

    public enum Kind { CIRCULAR, EMERGENCY, MINUTES }

    /** Who a notice reaches: every approved resident, those with the OWNER role, or the committee. */
    public enum Audience { ALL_RESIDENTS, OWNERS, COMMITTEE }

    public enum Status { DRAFT, PUBLISHED }

    public boolean expiredOn(LocalDate day) {
        return expiresOn != null && day.isAfter(expiresOn);
    }
}
