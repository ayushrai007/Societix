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

        assertThat(controller.receive("whatsapp", tenant, event, signature(), form()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        verify(fallback).fallbackAfterWhatsAppFailure(tenant, event);
    }

    @Test
    void changedCallbackStatusIsRejectedBeforeDatabaseAccess() throws Exception {
        configureGateway();
        var tampered = form();
        tampered.set("MessageStatus", "delivered");

        assertThat(controller.receive("whatsapp", tenant, event, signature(), tampered).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(attempts, fallback);
    }

    private void configureGateway() {
        when(gateway.acceptsCallbacks()).thenReturn(true);
        when(gateway.callbackUrl("whatsapp", tenant, event)).thenReturn(url);
        when(gateway.authToken()).thenReturn(token);
        when(gateway.matchesAccount(accountSid)).thenReturn(true);
    }

    private LinkedMultiValueMap<String, String> form() {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("MessageStatus", "undelivered");
        form.add("AccountSid", accountSid);
        form.add("MessageSid", messageSid);
        return form;
    }

    private String signature() throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(token.getBytes(UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(
                mac.doFinal((url + "AccountSid" + accountSid + "MessageSid" + messageSid
                        + "MessageStatusundelivered").getBytes(UTF_8)));
    }
}
