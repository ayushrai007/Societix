package com.societix.platform.notification.internal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.util.LinkedMultiValueMap;

class TwilioStatusWebhookControllerTest {

    private final UUID tenant = UUID.randomUUID();
    private final UUID event = UUID.randomUUID();
    private final String accountSid = "AC" + "0".repeat(32);
    private final String messageSid = "SM" + "1".repeat(32);
    private final String token = "test-token";
    private final String url = "https://example.com/webhooks/twilio/whatsapp/" + tenant + "/" + event;
    private final TwilioMessagingGateway gateway = mock(TwilioMessagingGateway.class);
    private final NotificationDeliveryAttemptStore attempts = mock(NotificationDeliveryAttemptStore.class);
    private final NotificationFallbackDispatcher fallback = mock(NotificationFallbackDispatcher.class);
    private final TwilioStatusWebhookController controller = new TwilioStatusWebhookController(gateway, attempts, fallback);

    @Test
    void signedUndeliveredCallbackResumesAtSms() throws Exception {
        configureGateway();
        when(attempts.recordTwilioStatus(tenant, event, "whatsapp", "FAILED")).thenReturn(true);

        assertThat(controller.receive("whatsapp", tenant, event,
                        signature(accountSid, "undelivered"), form(accountSid, "undelivered")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        verify(fallback).fallbackAfterWhatsAppFailure(tenant, event);
    }

    @Test
    void changedCallbackStatusIsRejectedBeforeDatabaseAccess() throws Exception {
        configureGateway();
        assertRejected("whatsapp", signature(accountSid, "undelivered"), form(accountSid, "delivered"));
    }

    @Test
    void unsignedCallbackIsRejectedBeforeDatabaseAccess() {
        configureGateway();
        assertRejected("whatsapp", null, form(accountSid, "sent"));
    }

    @Test
    void signedCallbackForAnotherAccountIsRejectedBeforeDatabaseAccess() throws Exception {
        configureGateway();
        String otherAccount = "AC" + "1".repeat(32);
        assertRejected("whatsapp", signature(otherAccount, "sent"), form(otherAccount, "sent"));
    }

    @Test
    void unknownChannelIsRejectedBeforeDatabaseAccess() throws Exception {
        configureGateway();
        assertRejected("in-app", signature(accountSid, "sent"), form(accountSid, "sent"));
    }

    @Test
    void testCredentialsRejectCallbacksBeforeDatabaseAccess() throws Exception {
        configureGateway();
        when(gateway.acceptsCallbacks()).thenReturn(false);
        assertRejected("whatsapp", signature(accountSid, "sent"), form(accountSid, "sent"));
    }

    @ParameterizedTest
    @CsvSource({
        "sent, SENT", "delivered, DELIVERED", "read, DELIVERED",
        "failed, FAILED", "undelivered, FAILED", "canceled, FAILED"
    })
    void mapsSupportedStatuses(String providerStatus, String status) throws Exception {
        configureGateway();

        assertThat(controller.receive("whatsapp", tenant, event,
                        signature(accountSid, providerStatus), form(accountSid, providerStatus)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        verify(attempts).recordTwilioStatus(tenant, event, "whatsapp", status);
        verifyNoInteractions(fallback);
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued", "sending"})
    void acknowledgesIntermediateStatusesWithoutDatabaseAccess(String providerStatus) throws Exception {
        configureGateway();

        assertThat(controller.receive("whatsapp", tenant, event,
                        signature(accountSid, providerStatus), form(accountSid, providerStatus)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        verifyNoInteractions(attempts, fallback);
    }

    private void assertRejected(String channel, String signature, LinkedMultiValueMap<String, String> form) {
        assertThat(controller.receive(channel, tenant, event, signature, form).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(attempts, fallback);
    }

    private void configureGateway() {
        when(gateway.acceptsCallbacks()).thenReturn(true);
        when(gateway.callbackUrl("whatsapp", tenant, event)).thenReturn(url);
        when(gateway.authToken()).thenReturn(token);
        when(gateway.matchesAccount(accountSid)).thenReturn(true);
    }

    private LinkedMultiValueMap<String, String> form(String account, String status) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("MessageStatus", status);
        form.add("AccountSid", account);
        form.add("MessageSid", messageSid);
        return form;
    }

    private String signature(String account, String status) throws Exception {
        return sign(token, url + "AccountSid" + account + "MessageSid" + messageSid + "MessageStatus" + status);
    }

    static String sign(String token, String signedPayload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(token.getBytes(UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(mac.doFinal(signedPayload.getBytes(UTF_8)));
    }
}
