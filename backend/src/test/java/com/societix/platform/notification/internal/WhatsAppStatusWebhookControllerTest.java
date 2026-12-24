package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

class WhatsAppStatusWebhookControllerTest {

    private static final String APP_SECRET = "test-meta-app-secret";
    private static final String VERIFY_TOKEN = "test-webhook-token";

    @Test
    void validSignedStatusCallbackIsCorrelatedToTenantAndEvent() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"entry":[{"changes":[{"value":{"statuses":[{
                  "id":"wamid.test-123",
                  "status":"delivered",
                  "biz_opaque_callback_data":"%s:%s"
                }]}}]}]}
                """.formatted(tenantId, eventId);
        byte[] rawPayload = payload.getBytes(StandardCharsets.UTF_8);
        WhatsAppDeliveryStateStore stateStore = mock(WhatsAppDeliveryStateStore.class);
        WhatsAppStatusWebhookController controller = controller(stateStore);

        assertThat(controller.receive(rawPayload, signature(rawPayload)).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(stateStore).recordProviderStatus(tenantId, eventId, "wamid.test-123", "delivered");
    }

    @Test
    void failedSignedStatusCallbackRecordsFailure() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"entry":[{"changes":[{"value":{"statuses":[{
                  "id":"wamid.test-456",
                  "status":"failed",
                  "biz_opaque_callback_data":"%s:%s"
                }]}}]}]}
                """.formatted(tenantId, eventId);
        byte[] rawPayload = payload.getBytes(StandardCharsets.UTF_8);
        WhatsAppDeliveryStateStore stateStore = mock(WhatsAppDeliveryStateStore.class);
        WhatsAppStatusWebhookController controller = controller(stateStore);

        assertThat(controller.receive(rawPayload, signature(rawPayload)).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(stateStore).recordProviderStatus(tenantId, eventId, "wamid.test-456", "failed");
    }

    @Test
    void rejectsUnsignedCallbackAndIncorrectVerificationToken() throws Exception {
        byte[] payload = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);
        WhatsAppStatusWebhookController controller = controller(mock(WhatsAppDeliveryStateStore.class));

        assertThat(controller.receive(payload, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.verify("subscribe", "wrong-token", "challenge").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.verify("subscribe", VERIFY_TOKEN, "challenge").getBody()).isEqualTo("challenge");
    }

    private WhatsAppStatusWebhookController controller(WhatsAppDeliveryStateStore stateStore) {
        return new WhatsAppStatusWebhookController(
                new WhatsAppWebhookSignatureVerifier(APP_SECRET),
                stateStore,
                JsonMapper.builder().build(),
                VERIFY_TOKEN);
    }

    private String signature(byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(APP_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload));
    }
}
