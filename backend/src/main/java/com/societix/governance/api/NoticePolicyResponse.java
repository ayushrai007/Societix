package com.societix.governance.api;

import com.societix.governance.domain.NoticePeriod;
import com.societix.governance.domain.NoticePolicy;
import java.time.Instant;
import java.util.UUID;

/**
 * The society's notice period. {@code isDefault} is true when the society has not set one and
 * {@code defaultMinimumNoticeDays} applies.
 */
public record NoticePolicyResponse(
        int minimumNoticeDays,
        boolean isDefault,
        int defaultMinimumNoticeDays,
        String dayCounting,
        UUID updatedBy,
        Instant updatedAt) {

    static NoticePolicyResponse from(NoticePolicy policy) {
        return new NoticePolicyResponse(
                policy.minimumNoticeDays(),
                policy.defaulted(),
                NoticePeriod.DEFAULT_MINIMUM_NOTICE_DAYS,
                "CLEAR_DAYS_IST",
                policy.updatedBy(),
                policy.updatedAt());
    }
}
