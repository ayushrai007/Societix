package com.societix.platform.notification.internal;

import java.util.UUID;

/**
 * SMS provider boundary. The event ID correlates delivery attempts and callbacks in Societix.
 * Twilio Message creation does not use it as a provider idempotency key.
 */
interface SmsGateway {

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);

    /** Whether a real provider is configured. Fail-closed stubs return false. */
    default boolean available() {
        return true;
    }
}
