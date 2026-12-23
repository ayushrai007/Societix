package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.societix.platform.notification.NotificationDeliveryException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class TwilioMessagingGatewayTest {

    private static final String PHONE = "+919876543210";
    private static final String TOKEN = "test-token-do-not-log";
    private static final String CONTENT_SID = "HX" + "0".repeat(32);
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

    @ParameterizedTest
    @ValueSource(strings = {"+14155238886", ""})
    void smsSimulationRejectsAnyOtherSenderBeforeSending(String sender) {
        assertThatThrownBy(() -> new TwilioMessagingGateway((tenant, resident) -> PHONE,
                JsonMapper.builder().build(), builder.build(), ACCOUNT, TOKEN, sender, "", "", false, "", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SMS simulation requires sender +15005550006");
        server.verify();
    }

    @Test
    void whatsappUsesPlatformCallbackAndApprovedTemplate() {
        var gateway = gateway(false);
        var expected = new LinkedMultiValueMap<String, String>();
        expected.add("From", "whatsapp:+14155238886");
        expected.add("To", "whatsapp:+919876543210");
        expected.add("ContentSid", CONTENT_SID);
        expected.add("StatusCallback", gateway.callbackUrl("whatsapp", society, event) + "#rp=ct,5xx&rc=2");
        server.expect(requestTo(MESSAGES)).andExpect(request -> {
            String payload = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
            assertThat(URLDecoder.decode(payload, StandardCharsets.UTF_8))
                    .contains("ContentVariables=", "\"1\":\"Multi line title\"", "\"2\":\"With long spaces\"")
                    .doesNotContain("Body=");
        }).andExpect(content().formDataContains(expected.toSingleValueMap()))
                .andRespond(withSuccess("{\"sid\":\"SM" + "1".repeat(32) + "\"}", MediaType.APPLICATION_JSON));
        gateway.send("whatsapp", society, UUID.randomUUID(), "Multi\nline\ttitle",
                "With      long spaces", event);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"429, true", "400, false"})
    void classifiesDefinitiveProviderRejections(int statusCode, boolean retryable) {
        server.expect(requestTo(MESSAGES)).andRespond(withStatus(HttpStatus.valueOf(statusCode)));

        var failure = catchThrowableOfType(NotificationDeliveryException.class, () -> send(gateway(false), "sms"));

        assertThat(failure.outcomeUnknown()).isFalse();
        assertThat(failure.retryable()).isEqualTo(retryable);
        server.verify();
    }

    @Test
    void liveWhatsappWithoutTemplateFailsAtStartup() {
        assertThatThrownBy(() -> gateway(false, false, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires an approved template");
    }

    @Test
    void sandboxRejectsCustomTemplateAtStartup() {
        assertThatThrownBy(() -> gateway(false, true, CONTENT_SID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no Content SID");
    }

    @Test
    void sandboxRejectsARegisteredSenderWithoutAnApprovedTemplate() {
        assertThatThrownBy(() -> new TwilioMessagingGateway((tenant, resident) -> PHONE,
                JsonMapper.builder().build(), builder.build(), ACCOUNT, TOKEN, "", "+14155550123", "", true,
                "https://example.com", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Sandbox requires sender");
    }

    @Test
    void sandboxSendsFreeFormWithoutTemplate() {
        var gateway = gateway(false, true, "");
        var expected = new LinkedMultiValueMap<String, String>();
        expected.add("From", "whatsapp:+14155238886");
        expected.add("To", "whatsapp:" + PHONE);
        expected.add("Body", "Notice\nHello");
        expected.add("StatusCallback", gateway.callbackUrl("whatsapp", society, event) + "#rp=ct,5xx&rc=2");
        server.expect(requestTo(MESSAGES)).andExpect(content().formData(expected))
                .andRespond(withSuccess("{\"sid\":\"SM" + "1".repeat(32) + "\"}", MediaType.APPLICATION_JSON));

        send(gateway, "whatsapp");
        server.verify();
    }

    @Test
    void ambiguousProviderFailureDoesNotExposePrivateData(CapturedOutput output) {
        String body = "Private notice body";
        server.expect(requestTo(MESSAGES))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body(TOKEN + " " + PHONE + " " + body));

        var failure = catchThrowableOfType(NotificationDeliveryException.class, () ->
                gateway(false).send("sms", society, UUID.randomUUID(), "Notice", body, event));

        assertThat(failure.outcomeUnknown()).isTrue();
        assertThat(failure.retryable()).isFalse();
        assertThat(failure.getMessage()).doesNotContain(TOKEN, PHONE, body);
        assertThat(output.getAll()).doesNotContain(TOKEN, PHONE, body);
        server.verify();
    }

    private TwilioMessagingGateway gateway(boolean test) {
        return gateway(test, false, test ? "" : CONTENT_SID);
    }

    private TwilioMessagingGateway gateway(boolean test, boolean sandbox, String contentSid) {
        return new TwilioMessagingGateway((tenant, resident) -> PHONE, JsonMapper.builder().build(),
                builder.build(), ACCOUNT, TOKEN, "+15005550006",
                test ? "" : "+14155238886", contentSid, sandbox, "https://example.com", test);
    }

    private void send(TwilioMessagingGateway gateway, String channel) {
        gateway.send(channel, society, UUID.randomUUID(), "Notice", "Hello", event);
    }
}
