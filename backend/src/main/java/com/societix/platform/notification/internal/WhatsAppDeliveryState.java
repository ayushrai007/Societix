package com.societix.platform.notification.internal;

/** Durable provider-side state for one WhatsApp outbox event. */
enum WhatsAppDeliveryState {
    SUBMITTING,
    RETRYABLE,
    ACCEPTED,
    SENT,
    DELIVERED,
    READ,
    FAILED;

    boolean isResolved() {
        return this == ACCEPTED || this == SENT || this == DELIVERED || this == READ || this == FAILED;
    }
}
