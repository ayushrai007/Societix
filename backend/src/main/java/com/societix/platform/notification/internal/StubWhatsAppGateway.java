package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** No-provider local stub. It fails delivery so the outbox retries and eventually parks the event. */
@Component
@ConditionalOnProperty(
        name = "societix.notifications.whatsapp.enabled", havingValue = "false", matchIfMissing = true)
class StubWhatsAppGateway implements WhatsAppGateway {

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID idempotencyKey) {
        throw new NotificationDeliveryException("WhatsApp delivery is not configured", false);
    }

    @Override
    public boolean available() {
        return false;
    }
}
