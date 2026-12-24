package com.societix.platform.notification.internal;

import java.util.UUID;

/** Provider transport boundary for WhatsApp delivery. */
public interface WhatsAppGateway {

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);

    /** Whether a real provider is configured. Fail-closed stubs return false. */
    default boolean available() {
        return true;
    }
}
