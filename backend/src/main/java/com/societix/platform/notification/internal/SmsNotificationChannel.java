package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationChannel;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** SMS fallback adapter. The default gateway fails closed until a provider is configured. */
@Component
class SmsNotificationChannel implements NotificationChannel {

    private final SmsGateway gateway;

    SmsNotificationChannel(SmsGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public String channelKey() {
        return NotificationChannel.SMS;
    }

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        gateway.send(societyId, residentId, title, body, eventId);
    }

    @Override
    public boolean available() {
        return gateway.available();
    }
}
