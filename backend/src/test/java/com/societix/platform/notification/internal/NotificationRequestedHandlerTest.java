package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationDeliveryException;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.outbox.OutboxMessage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class NotificationRequestedHandlerTest {

    @Test
    void failedChannelEscalatesToNextAndStopsAfterSuccess() {
        NotificationChannel inApp = channel(NotificationChannel.IN_APP);
        NotificationChannel whatsapp = channel(NotificationChannel.WHATSAPP);
        NotificationChannel sms = channel(NotificationChannel.SMS);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        UUID eventId = UUID.randomUUID();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        when(attempts.begin(societyId, eventId, NotificationChannel.IN_APP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        when(attempts.begin(societyId, eventId, NotificationChannel.WHATSAPP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        org.mockito.Mockito.doThrow(new NotificationDeliveryException("in-app unavailable", false))
                .when(inApp).send(societyId, residentId, "Notice", "Service update", eventId);

        handler(attempts, inApp, whatsapp, sms).handle(message(eventId, societyId, residentId, "in-app"));

        verify(inApp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(sms, never()).send(any(), any(), any(), any(), any());
        verify(attempts).markFailed(societyId, eventId, NotificationChannel.IN_APP);
        verify(attempts).markSent(societyId, eventId, NotificationChannel.WHATSAPP);
    }

    @Test
    void failedWhatsAppEscalatesToSms() {
        NotificationChannel whatsapp = channel(NotificationChannel.WHATSAPP);
        NotificationChannel sms = channel(NotificationChannel.SMS);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        UUID eventId = UUID.randomUUID();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        when(attempts.begin(societyId, eventId, NotificationChannel.WHATSAPP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        when(attempts.begin(societyId, eventId, NotificationChannel.SMS))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        org.mockito.Mockito.doThrow(new NotificationDeliveryException("rejected", false))
                .when(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);

        handler(attempts, whatsapp, sms).handle(message(eventId, societyId, residentId, "whatsapp"));

        verify(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(sms).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(attempts).markFailed(societyId, eventId, NotificationChannel.WHATSAPP);
        verify(attempts).markSent(societyId, eventId, NotificationChannel.SMS);
    }

    @Test
    void duplicateEventSkipsPreviouslyAttemptedChannels() {
        NotificationChannel inApp = channel(NotificationChannel.IN_APP);
        NotificationChannel whatsapp = channel(NotificationChannel.WHATSAPP);
        NotificationChannel sms = channel(NotificationChannel.SMS);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        UUID eventId = UUID.randomUUID();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        when(attempts.begin(societyId, eventId, NotificationChannel.IN_APP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START)
                .thenReturn(NotificationDeliveryAttemptStore.Decision.SKIP_FAILED);
        when(attempts.begin(societyId, eventId, NotificationChannel.WHATSAPP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START)
                .thenReturn(NotificationDeliveryAttemptStore.Decision.COMPLETE);
        org.mockito.Mockito.doThrow(new NotificationDeliveryException("unavailable", false))
                .when(inApp).send(societyId, residentId, "Notice", "Service update", eventId);

        NotificationRequestedHandler handler = handler(attempts, inApp, whatsapp, sms);
        OutboxMessage message = message(eventId, societyId, residentId, "in-app");
        handler.handle(message);
        handler.handle(message);

        verify(inApp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(sms, never()).send(any(), any(), any(), any(), any());
    }

    @Test
    void ambiguousExternalOutcomeStopsFallbackAndSuppressesDuplicateSends() {
        NotificationChannel whatsapp = channel(NotificationChannel.WHATSAPP);
        NotificationChannel sms = channel(NotificationChannel.SMS);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        UUID eventId = UUID.randomUUID();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        when(attempts.begin(societyId, eventId, NotificationChannel.WHATSAPP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START)
                .thenReturn(NotificationDeliveryAttemptStore.Decision.OUTCOME_UNKNOWN);
        org.mockito.Mockito.doThrow(new NotificationDeliveryException("unknown", true))
                .when(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);
        NotificationRequestedHandler handler = handler(attempts, whatsapp, sms);
        OutboxMessage message = message(eventId, societyId, residentId, "whatsapp");

        assertThatThrownBy(() -> handler.handle(message))
                .isInstanceOf(NotificationDeliveryException.class);
        assertThatThrownBy(() -> handler.handle(message))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessageContaining("duplicate send suppressed");
        verify(whatsapp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(sms, never()).send(any(), any(), any(), any(), any());
        verify(attempts).markUnknown(societyId, eventId, NotificationChannel.WHATSAPP);
    }

    @Test
    void unknownChannelKeyFailsInsteadOfSilentlyDroppingTheEvent() {
        NotificationChannel inApp = channel(NotificationChannel.IN_APP);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        OutboxMessage message = message(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "unknown");

        assertThatThrownBy(() -> handler(attempts, inApp).handle(message))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown notification channel in outbox event");
        verify(inApp, never()).send(any(), any(), any(), any(), any());
    }

    private static NotificationChannel channel(String key) {
        NotificationChannel channel = mock(NotificationChannel.class);
        when(channel.channelKey()).thenReturn(key);
        return channel;
    }

    @Test
    void summaryGoesToNonInAppChannelsWhileInAppGetsTheFullBody() {
        NotificationChannel inApp = channel(NotificationChannel.IN_APP);
        NotificationChannel whatsapp = channel(NotificationChannel.WHATSAPP);
        NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
        UUID eventId = UUID.randomUUID();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        when(attempts.begin(societyId, eventId, NotificationChannel.IN_APP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        when(attempts.begin(societyId, eventId, NotificationChannel.WHATSAPP))
                .thenReturn(NotificationDeliveryAttemptStore.Decision.START);
        org.mockito.Mockito.doThrow(new NotificationDeliveryException("in-app unavailable", false))
                .when(inApp).send(societyId, residentId, "Notice", "Service update", eventId);
        OutboxMessage message = message(eventId, societyId, residentId, "in-app");
        ((tools.jackson.databind.node.ObjectNode) message.payload()).put("summary", "Short");

        handler(attempts, inApp, whatsapp).handle(message);

        verify(inApp).send(societyId, residentId, "Notice", "Service update", eventId);
        verify(whatsapp).send(societyId, residentId, "Notice", "Short", eventId);
    }

    private static NotificationRequestedHandler handler(
            NotificationDeliveryAttemptStore attempts, NotificationChannel... channels) {
        return new NotificationRequestedHandler(List.of(channels), attempts);
    }

    private static OutboxMessage message(UUID eventId, UUID societyId, UUID residentId, String preferredChannel) {
        var payload = JsonMapper.builder().build().createObjectNode()
                .put("residentId", residentId.toString())
                .put("channelKey", preferredChannel)
                .put("title", "Notice")
                .put("body", "Service update");
        return new OutboxMessage(eventId, societyId, NotificationService.EVENT_TYPE, payload, Instant.now());
    }
}
