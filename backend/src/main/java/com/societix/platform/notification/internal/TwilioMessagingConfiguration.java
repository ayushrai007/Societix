package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationChannel;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "societix.notifications.twilio.enabled", havingValue = "true")
class TwilioMessagingConfiguration {

    @Bean
    RestClient twilioRestClient() {
        var factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().baseUrl("https://api.twilio.com").requestFactory(factory).build();
    }

    @Bean
    @Primary
    @Conditional(SmsSenderConfigured.class)
    SmsGateway twilioSmsGateway(TwilioMessagingGateway gateway) {
        return (society, resident, title, body, event) ->
                gateway.send(NotificationChannel.SMS, society, resident, title, body, event);
    }

    @Bean
    @Primary
    @ConditionalOnProperty(name = "societix.notifications.twilio.test-credentials", havingValue = "false")
    @Conditional(WhatsAppSenderConfigured.class)
    WhatsAppGateway twilioWhatsAppGateway(
            TwilioMessagingGateway gateway,
            @Value("${societix.notifications.whatsapp.enabled:false}") boolean metaEnabled) {
        if (metaEnabled) {
            throw new IllegalStateException("Configure only one WhatsApp provider: Meta or Twilio");
        }
        return (society, resident, title, body, event) ->
                gateway.send(NotificationChannel.WHATSAPP, society, resident, title, body, event);
    }

    static class SmsSenderConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !context.getEnvironment().getProperty("societix.notifications.twilio.sms-from", "").isBlank();
        }
    }

    static class WhatsAppSenderConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !context.getEnvironment().getProperty("societix.notifications.twilio.whatsapp-from", "").isBlank();
        }
    }
}
