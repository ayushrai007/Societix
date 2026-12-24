package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.WhatsAppTemplateText;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * SOC-30 adapter that routes WhatsApp deliveries through the configured provider gateway. Title and body
 * become template body parameters, so they are made single-line and length-capped first
 * ({@link WhatsAppTemplateText}).
 */
@Component
public class WhatsAppNotificationChannel implements NotificationChannel {

    private final WhatsAppGateway gateway;

    public WhatsAppNotificationChannel(WhatsAppGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public String channelKey() {
        return NotificationChannel.WHATSAPP;
    }

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        gateway.send(
                societyId, residentId, WhatsAppTemplateText.title(title), WhatsAppTemplateText.body(body), eventId);
    }

    @Override
    public boolean available() {
        return gateway.available();
    }
}
