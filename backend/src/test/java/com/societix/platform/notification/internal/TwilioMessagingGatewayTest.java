package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.societix.platform.notification.NotificationDeliveryException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class TwilioMessagingGatewayTest {

    private static final String ACCOUNT = "AC" + "0".repeat(32);
    private static final String MESSAGES = "https://api.twilio.com/2010-04-01/Accounts/" + ACCOUNT + "/Messages.json";
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://api.twilio.com");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final UUID society = UUID.randomUUID();
    private final UUID event = UUID.randomUUID();

    @Test
    void smsTestCredentialsSubmitWithoutCallback() {
        var expected = new LinkedMultiValueMap<String, String>();
        expected.add("From", "+15005550006");
        expected.add("To", "+919876543210");
        expected.add("Body", "Notice\nHello");
        server.expect(requestTo(MESSAGES)).andExpect(method(HttpMethod.POST)).andExpect(content().formData(expected))
                .andRespond(withSuccess("{\"sid\":\"SM" + "1".repeat(32) + "\"}", MediaType.APPLICATION_JSON));

        send(gateway(true), "sms");
        server.verify();
    }

    @Test
    void whatsappUsesPlatformCallbackAndApprovedTemplate() {
        var gateway = gateway(false);
        var expected = new LinkedMultiValueMap<String, String>();
        expected.add("From", "whatsapp:+14155238886");
        expected.add("To", "whatsapp:+919876543210");
        expected.add("ContentSid", "HX" + "0".repeat(32));
        expected.add("StatusCallback", gateway.callbackUrl("whatsapp", society, event));
        server.expect(requestTo(MESSAGES)).andExpect(request -> {
            String payload = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
            assertThat(payload).contains("ContentVariables=").doesNotContain("Body=");
        }).andExpect(content().formDataContains(expected.toSingleValueMap()))
                .andRespond(withSuccess("{\"sid\":\"SM" + "1".repeat(32) + "\"}", MediaType.APPLICATION_JSON));
        send(gateway, "whatsapp");
        server.verify();
    }

    @Test
    void serverErrorIsAmbiguousAndCannotTriggerAnotherSend() {
        server.expect(requestTo(MESSAGES)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        var failure = catchThrowableOfType(NotificationDeliveryException.class, () -> send(gateway(false), "sms"));

        assertThat(failure.outcomeUnknown()).isTrue();
        assertThat(failure.retryable()).isFalse();
        server.verify();
    }

    private TwilioMessagingGateway gateway(boolean test) {
        return new TwilioMessagingGateway((tenant, resident) -> "+919876543210", JsonMapper.builder().build(),
                builder.build(), ACCOUNT, "test-token", "+15005550006",
                test ? "" : "+14155238886", test ? "" : "HX" + "0".repeat(32), "https://example.com", test);
    }

    private void send(TwilioMessagingGateway gateway, String channel) {
        gateway.send(channel, society, UUID.randomUUID(), "Notice", "Hello", event);
    }
}
