package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A society's minimum notice period. {@code defaulted} is true when the society has not set one and
 * {@link NoticePeriod#DEFAULT_MINIMUM_NOTICE_DAYS} applies; {@code updatedBy} and {@code updatedAt}
 * are then null.
 */
public record NoticePolicy(int minimumNoticeDays, boolean defaulted, UUID updatedBy, Instant updatedAt) {

    public static NoticePolicy defaultPolicy() {
        return new NoticePolicy(NoticePeriod.DEFAULT_MINIMUM_NOTICE_DAYS, true, null, null);
    }
}
