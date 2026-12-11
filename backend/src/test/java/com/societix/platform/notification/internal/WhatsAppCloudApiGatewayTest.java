package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.societix.platform.notification.ResidentContactResolver;
import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class WhatsAppCloudApiGatewayTest {

    private static final String TOKEN = "test-access-token-do-not-log";
    private static final String PHONE = "+919876543210";
    private static final String BODY = "Private notification body";

    @Test
    void sendsApprovedTemplateWithTenantResolvedRecipientAndEventCorrelation() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID societyId = UUID.randomUUID();
        UUID residentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        ResidentContactResolver resolver = (requestedSociety, requestedResident) -> {
            assertThat(requestedSociety).isEqualTo(societyId);
            assertThat(requestedResident).isEqualTo(residentId);
            return PHONE;
        };
        server.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().json("""
                        {
                          "messaging_product": "whatsapp",
                          "to": "919876543210",
                          "type": "template",
                          "template": {
                            "name": "societix_notice",
                            "language": {"code": "en_US"},
                            "components": [{"type": "body", "parameters": [
                              {"type": "text", "text": "Committee notice"},
                              {"type": "text", "text": "Private notification body"}
                            ]}]
                          },
                          "biz_opaque_callback_data": "%s:%s"
                        }
                        """.formatted(societyId, eventId)))
                .andRespond(withSuccess("{\"messages\":[{\"id\":\"wamid.test-123\"}]}",
                        org.springframework.http.MediaType.APPLICATION_JSON));

        gateway(resolver, builder.build()).send(societyId, residentId, "Committee notice", BODY, eventId);

        server.verify();
    }

    @Test
    void providerFailureIsSanitizedAndDoesNotLogCredentialsRecipientOrMessage(CapturedOutput output) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://graph.facebook.com/v27.0/123456789/messages"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY)
                        .body("provider echoed " + TOKEN + " " + PHONE + " " + BODY));
        WhatsAppCloudApiGateway gateway = gateway((societyId, residentId) -> PHONE, builder.build());

        assertThatThrownBy(() -> gateway.send(
                        UUID.randomUUID(), UUID.randomUUID(), "Private title", BODY, UUID.randomUUID()))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessage("WhatsApp Cloud API delivery outcome is unknown")
                .satisfies(error -> assertThat(((NotificationDeliveryException) error).outcomeUnknown())
                        .isTrue());

        server.verify();
        assertThat(output.getAll())
                .doesNotContain(TOKEN)
                .doesNotContain(PHONE)
                .doesNotContain(BODY);
    }

    @Test
    void invalidResolvedPhoneFailsWithoutCallingProvider() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        WhatsAppCloudApiGateway gateway = gateway((societyId, residentId) -> "not-a-phone", builder.build());

        assertThatThrownBy(() -> gateway.send(
                        UUID.randomUUID(), UUID.randomUUID(), "Title", "Body", UUID.randomUUID()))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessage("Resident WhatsApp contact is missing or invalid")
                .satisfies(error -> assertThat(((NotificationDeliveryException) error).outcomeUnknown())
                        .isFalse());

        server.verify();
    }

    private WhatsAppCloudApiGateway gateway(ResidentContactResolver resolver, RestClient restClient) {
        WhatsAppDeliveryStateStore stateStore = mock(WhatsAppDeliveryStateStore.class);
        when(stateStore.beginSubmission(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(WhatsAppDeliveryStateStore.SubmissionDecision.SEND);
        return new WhatsAppCloudApiGateway(
                resolver,
                stateStore,
                JsonMapper.builder().build(),
                restClient,
                "v27.0",
                "123456789",
                TOKEN,
                "societix_notice",
                "en_US");
    }
}
