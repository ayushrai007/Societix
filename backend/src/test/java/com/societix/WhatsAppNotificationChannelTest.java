package com.societix;

import static org.mockito.Mockito.verify;

import com.societix.platform.notification.WhatsAppTemplateText;
import com.societix.platform.notification.internal.WhatsAppGateway;
import com.societix.platform.notification.internal.WhatsAppNotificationChannel;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WhatsAppNotificationChannelTest {

    @Test
    void delegatesToWhatsAppTransportWithEventIdempotencyKey() {
        WhatsAppGateway gateway = org.mockito.Mockito.mock(WhatsAppGateway.class);
        WhatsAppNotificationChannel channel = new WhatsAppNotificationChannel(gateway);
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        channel.send(societyId, residentId, "Notice", "Service update", eventId);

        verify(gateway).send(societyId, residentId, "Notice", "Service update", eventId);
    }

    @Test
    void sendsSingleLineLengthCappedTemplateParameters() {
        WhatsAppGateway gateway = org.mockito.Mockito.mock(WhatsAppGateway.class);
        WhatsAppNotificationChannel channel = new WhatsAppNotificationChannel(gateway);
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        channel.send(societyId, residentId, "Notice\tof AGM", "Line one\n\nLine two   " + "x".repeat(900), eventId);

        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(gateway).send(
                org.mockito.ArgumentMatchers.eq(societyId),
                org.mockito.ArgumentMatchers.eq(residentId),
                org.mockito.ArgumentMatchers.eq("Notice of AGM"),
                body.capture(),
                org.mockito.ArgumentMatchers.eq(eventId));
        org.assertj.core.api.Assertions.assertThat(body.getValue())
                .startsWith("Line one Line two x")
                .doesNotContain("\n", "\t", "  ")
                .hasSize(WhatsAppTemplateText.BODY_MAX_CHARS);
    }
}
