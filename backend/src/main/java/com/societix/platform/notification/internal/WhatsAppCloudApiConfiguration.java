package com.societix.platform.notification.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** HTTP client configuration used only when WhatsApp Cloud API delivery is enabled. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "societix.notifications.whatsapp.enabled", havingValue = "true")
class WhatsAppCloudApiConfiguration {

    @Bean
    RestClient whatsappRestClient() {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().requestFactory(requestFactory).build();
    }
}
