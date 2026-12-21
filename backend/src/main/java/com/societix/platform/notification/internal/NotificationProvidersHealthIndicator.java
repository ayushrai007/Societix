package com.societix.platform.notification.internal;

import com.societix.platform.health.ReadinessStatuses;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Readiness: which notification channels can send (SOC-43). A channel backed by a fail-closed stub is
 * {@code UNAVAILABLE}; deliveries skip to the next channel or park. The overall status is
 * {@link ReadinessStatuses#UNAVAILABLE} when any channel is, which keeps the instance in traffic.
 */
@Component("notificationProviders")
class NotificationProvidersHealthIndicator implements HealthIndicator {

    private final WhatsAppGateway whatsApp;
    private final SmsGateway sms;

    NotificationProvidersHealthIndicator(WhatsAppGateway whatsApp, SmsGateway sms) {
        this.whatsApp = whatsApp;
        this.sms = sms;
    }

    @Override
    public Health health() {
        Map<String, String> channels = new LinkedHashMap<>();
        channels.put("in-app", "UP");
        channels.put("whatsapp", whatsApp instanceof StubWhatsAppGateway ? "UNAVAILABLE" : "UP");
        channels.put("sms", sms instanceof StubSmsGateway ? "UNAVAILABLE" : "UP");
        Health.Builder health = channels.containsValue("UNAVAILABLE")
                ? Health.status(ReadinessStatuses.UNAVAILABLE)
                : Health.up();
        return health.withDetails(Map.copyOf(channels)).build();
    }
}
