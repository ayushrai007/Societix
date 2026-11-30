package com.societix.platform.notification;

import java.util.UUID;

/**
 * Adapter for a resident notification channel. The outbox event ID is the stable correlation key;
 * database-backed adapters can use it to deduplicate, while external providers may only echo it in
 * delivery callbacks.
 */
public interface NotificationChannel {

    String IN_APP = "in-app";
    String WHATSAPP = "whatsapp";

    String channelKey();

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);
}
