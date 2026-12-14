package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StubWhatsAppGatewayTest {

    @Test
    void unconfiguredGatewayFailsDeliveryWithoutIncludingMessageContent() {
        StubWhatsAppGateway gateway = new StubWhatsAppGateway();

        assertThatThrownBy(() -> gateway.send(
                        UUID.randomUUID(), UUID.randomUUID(), "Private title", "Private body", UUID.randomUUID()))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessage("WhatsApp delivery is not configured")
                .satisfies(error -> assertThat(((NotificationDeliveryException) error).outcomeUnknown())
                        .isFalse());
    }
}
