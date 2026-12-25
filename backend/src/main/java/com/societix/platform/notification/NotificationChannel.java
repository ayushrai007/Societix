package com.societix.platform.notification;

import java.util.List;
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

    /** SOC-31 escalation order. Delivery starts at a request's channel and moves forward from it. */
    List<String> ESCALATION_ORDER = List.of(IN_APP, WHATSAPP, SMS);

    /**
     * The channels a request starting at {@code firstChannel} may be attempted on, in order.
     *
     * @throws IllegalArgumentException if {@code firstChannel} is not in {@link #ESCALATION_ORDER}
     */
    static List<String> routeFrom(String firstChannel) {
        int index = ESCALATION_ORDER.indexOf(firstChannel);
        if (index < 0) {
            throw new IllegalArgumentException("Unknown notification channel");
        }
        return ESCALATION_ORDER.subList(index, ESCALATION_ORDER.size());
    }

    String channelKey();

    /**
     * Whether this channel has a provider that can send right now. A channel backed by a fail-closed
     * stub (SMS until a provider is configured, WhatsApp while its gateway is disabled) is unavailable.
     */
    default boolean available() {
        return true;
    }

    void send(UUID societyId, UUID residentId, String title, String body, UUID eventId);

    /**
     * Sends with the record the notification is about (SOC-32). Only the in-app inbox stores the link;
     * other channels ignore it.
     */
    default void send(UUID societyId, UUID residentId, String title, String body, UUID eventId, DeepLink link) {
        send(societyId, residentId, title, body, eventId);
    }
}
