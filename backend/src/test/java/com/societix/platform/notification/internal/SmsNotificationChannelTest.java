package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SmsNotificationChannelTest {

    @Test
    void unconfiguredSmsGatewayFailsClosedWithoutAmbiguousSendOutcome() {
        SmsNotificationChannel channel = new SmsNotificationChannel(new StubSmsGateway());

        assertThatThrownBy(() -> channel.send(
                        UUID.randomUUID(), UUID.randomUUID(), "Notice", "Service update", UUID.randomUUID()))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessage("SMS delivery is not configured")
                .satisfies(error -> assertThat(((NotificationDeliveryException) error).outcomeUnknown())
                        .isFalse());
    }

    @Test
    void unconfiguredSmsChannelReportsItselfUnavailable() {
        assertThat(new SmsNotificationChannel(new StubSmsGateway()).available()).isFalse();
    }

    @Test
    void stubWhatsAppChannelReportsItselfUnavailable() {
        assertThat(new WhatsAppNotificationChannel(new StubWhatsAppGateway()).available()).isFalse();
    }
}
