package com.societix.platform.notification.internal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.TestcontainersConfiguration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "societix.outbox.poller.enabled=false",
    "societix.notifications.twilio.enabled=true",
    "societix.notifications.twilio.account-sid=" + TwilioStatusWebhookIT.ACCOUNT,
    "societix.notifications.twilio.auth-token=" + TwilioStatusWebhookIT.TOKEN,
    "societix.notifications.twilio.sms-from=+15005550006",
    "societix.notifications.twilio.public-base-url=https://example.com"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(TestcontainersConfiguration.class)
class TwilioStatusWebhookIT {

    static final String ACCOUNT = "AC" + "00000000000000000000000000000000";
    static final String TOKEN = "callback-test-token";

    @Autowired private MockMvc mvc;

    @Test
    void signedFormCallbackPassesThroughActualSecurityChainWithoutBearerToken() throws Exception {
        String path = "/webhooks/twilio/sms/" + UUID.randomUUID() + "/" + UUID.randomUUID();
        String messageSid = "SM" + "1".repeat(32);
        String form = "MessageStatus=delivered&MessageSid=" + messageSid + "&AccountSid=" + ACCOUNT;
        String signature = TwilioStatusWebhookControllerTest.sign(TOKEN,
                "https://example.com" + path + "AccountSid" + ACCOUNT + "MessageSid" + messageSid
                        + "MessageStatusdelivered");

        mvc.perform(post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(form)
                        .header("X-Twilio-Signature", signature))
                .andExpect(status().isOk());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(form))
                .andExpect(status().isForbidden());
    }
}
