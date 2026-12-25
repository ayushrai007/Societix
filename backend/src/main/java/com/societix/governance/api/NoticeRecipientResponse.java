package com.societix.governance.api;

import com.societix.governance.data.NoticeRepository;
import java.time.Instant;
import java.util.UUID;

/** One frozen recipient of a published notice: who, on which channel, and when they read it. */
public record NoticeRecipientResponse(
        UUID residentId, String preferredChannel, String firstChannel, Instant queuedAt, Instant readAt) {

    static NoticeRecipientResponse from(NoticeRepository.Delivery delivery) {
        return new NoticeRecipientResponse(delivery.residentId(), delivery.preferredChannel(), delivery.firstChannel(),
                delivery.queuedAt(), delivery.readAt());
    }
}
