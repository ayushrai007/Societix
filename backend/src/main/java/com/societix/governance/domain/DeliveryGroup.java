package com.societix.governance.domain;

import com.societix.platform.notification.NotificationDispatch;
import java.util.List;

/**
 * How many of a notice's recipients share exactly the same delivery facts: everything
 * {@link DeliveryProof#outcomeOf} reads. The database does the counting and {@code DeliveryProof} does
 * the judging, so totals over a whole notice follow the same rules as each recipient's row.
 */
public record DeliveryGroup(
        String firstChannel,
        NotificationDispatch.OutboxState outboxState,
        List<DeliveryProof.AttemptState> attempts,
        int recipients) {}
