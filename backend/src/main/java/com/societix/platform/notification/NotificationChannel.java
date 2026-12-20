package com.societix.platform.notification;

import java.util.UUID;

/**
 * Adapter for a resident notification channel. The outbox event ID is the stable correlation key;
 * database-backed adapters can use it to deduplicate, while external providers may only echo it in
 * delivery callbacks. Definite rejections should throw {@link NotificationDeliveryException} with
 * an unambiguous outcome; uncertain external results must set {@code outcomeUnknown} to true.
 */
public interface NotificationChannel {

    String IN_APP = "in-app";
    String WHATSAPP = "whatsapp";
    String SMS = "sms";

    String channelKey();

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);

    /**
     * Sends with the record the notification is about (SOC-32). Only the in-app inbox stores the link;
     * other channels ignore it.
     */
    default void send(UUID societyId, UUID residentId, String title, String body, UUID eventId, DeepLink link) {
        send(societyId, residentId, title, body, eventId);
    }
}
