package com.societix.platform.notification.internal;

import java.util.UUID;

/** Provider boundary for future SMS delivery. The event ID is the stable provider idempotency key. */
interface SmsGateway {

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);

    /** Whether a real provider is configured. Fail-closed stubs return false. */
    default boolean available() {
        return true;
    }
}
