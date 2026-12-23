package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TwilioMessagingConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TwilioMessagingConfiguration.class)
            .withBean(TwilioMessagingGateway.class, () -> mock(TwilioMessagingGateway.class))
            .withPropertyValues(
                    "societix.notifications.twilio.enabled=true",
                    "societix.notifications.twilio.test-credentials=false");

    @Test
    void smsOnlyLeavesMetaAsWhatsappProvider() {
        WhatsAppGateway meta = mock(WhatsAppGateway.class);
        runner.withBean("metaWhatsAppGateway", WhatsAppGateway.class, () -> meta)
                .withPropertyValues("societix.notifications.whatsapp.enabled=true",
                        "societix.notifications.twilio.sms-from=+14155238886",
                        "societix.notifications.twilio.whatsapp-from=")
                .run(context -> {
                    assertThat(context).hasSingleBean(SmsGateway.class);
                    assertThat(context).hasSingleBean(WhatsAppGateway.class);
                    assertThat(context.getBean(SmsGateway.class).available()).isTrue();
                    assertThat(context.getBean(WhatsAppGateway.class)).isSameAs(meta);
                });
    }

    @Test
    void whatsappOnlyKeepsTheSmsStubWhenNoSmsSenderIsConfigured() {
        SmsGateway stub = new StubSmsGateway();
        runner.withBean("stubSmsGateway", SmsGateway.class, () -> stub)
                .withPropertyValues("societix.notifications.twilio.whatsapp-from=+14155238886",
                        "societix.notifications.twilio.sms-from=")
                .run(context -> {
                    assertThat(context).hasBean("twilioWhatsAppGateway");
                    assertThat(context).hasSingleBean(SmsGateway.class);
                    assertThat(context.getBean(SmsGateway.class)).isSameAs(stub);
                    assertThat(context.getBean(SmsGateway.class).available()).isFalse();
                });
    }

    @Test
    void rejectsTwoWhatsappProvidersAtStartup() {
        runner.withPropertyValues("societix.notifications.twilio.whatsapp-from=+14155238886",
                        "societix.notifications.whatsapp.enabled=true")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseMessage("Configure only one WhatsApp provider: Meta or Twilio"));
    }
}
