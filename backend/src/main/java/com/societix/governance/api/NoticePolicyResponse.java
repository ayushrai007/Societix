package com.societix.governance.api;

import com.societix.governance.domain.NoticePeriod;
import com.societix.governance.domain.NoticePolicy;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The society's notice period. {@code configured} is false until a Secretary confirms one; until then
 * {@code minimumNoticeDays}, {@code confirmedBy} and {@code confirmedAt} are null and no meeting can be
 * scheduled or notice issued. {@code documentedStatutoryDays} lists the FR-2.1 periods for reference;
 * neither is applied by default.
 */
public record NoticePolicyResponse(
        boolean configured,
        Integer minimumNoticeDays,
        String dayCounting,
        List<Integer> documentedStatutoryDays,
        UUID confirmedBy,
        Instant confirmedAt) {

    static NoticePolicyResponse from(Optional<NoticePolicy> policy) {
        return new NoticePolicyResponse(
                policy.isPresent(),
                policy.map(NoticePolicy::minimumNoticeDays).orElse(null),
                "CLEAR_DAYS_IST",
                NoticePeriod.DOCUMENTED_STATUTORY_DAYS,
                policy.map(NoticePolicy::confirmedBy).orElse(null),
                policy.map(NoticePolicy::confirmedAt).orElse(null));
    }

    static NoticePolicyResponse from(NoticePolicy policy) {
        return from(Optional.of(policy));
    }
}
