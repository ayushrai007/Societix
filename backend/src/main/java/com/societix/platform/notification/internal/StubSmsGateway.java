package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Fail-closed until an approved SMS provider and DLT template are configured. */
@Component
class StubSmsGateway implements SmsGateway {

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        throw new NotificationDeliveryException("SMS delivery is not configured", false);
    }

    @Override
    public boolean available() {
        return false;
    }
}
