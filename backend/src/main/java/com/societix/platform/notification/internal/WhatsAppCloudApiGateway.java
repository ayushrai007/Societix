package com.societix.platform.notification.internal;

import com.societix.platform.notification.ResidentContactResolver;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

/** Sends an approved two-variable WhatsApp template through Meta's Cloud API. */
@Component
@ConditionalOnProperty(name = "societix.notifications.whatsapp.enabled", havingValue = "true")
class WhatsAppCloudApiGateway implements WhatsAppGateway {

    private static final String GRAPH_API_ROOT = "https://graph.facebook.com";
    private final ResidentContactResolver contactResolver;
    private final RestClient restClient;
    private final JsonMapper jsonMapper;
    private final String graphApiVersion;
    private final String phoneNumberId;
    private final String accessToken;
    private final String templateName;
    private final String templateLanguage;

    WhatsAppCloudApiGateway(
            ResidentContactResolver contactResolver,
            JsonMapper jsonMapper,
            RestClient whatsappRestClient,
            @Value("${societix.notifications.whatsapp.graph-api-version:}") String graphApiVersion,
            @Value("${societix.notifications.whatsapp.phone-number-id:}") String phoneNumberId,
            @Value("${societix.notifications.whatsapp.access-token:}") String accessToken,
            @Value("${societix.notifications.whatsapp.template-name:}") String templateName,
            @Value("${societix.notifications.whatsapp.template-language:}") String templateLanguage) {
        this.contactResolver = contactResolver;
        this.jsonMapper = jsonMapper;
        this.restClient = whatsappRestClient;
        this.graphApiVersion = require(graphApiVersion, "graph-api-version");
        this.phoneNumberId = require(phoneNumberId, "phone-number-id");
        this.accessToken = require(accessToken, "access-token");
        this.templateName = require(templateName, "template-name");
        this.templateLanguage = require(templateLanguage, "template-language");
        validateConfiguration();
    }

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        String recipient = contactResolver.resolveWhatsAppNumber(societyId, residentId);
        if (recipient == null || !recipient.matches("\\+[1-9][0-9]{7,14}")) {
            throw new IllegalStateException("Resident WhatsApp contact is missing or invalid");
        }

        CloudApiMessage request = new CloudApiMessage(
                "whatsapp",
                recipient.substring(1),
                "template",
                new Template(
                        templateName,
                        new Language(templateLanguage),
                        List.of(new Component("body", List.of(
                                new Parameter("text", title), new Parameter("text", body))))),
                eventId.toString());
        URI endpoint = URI.create(GRAPH_API_ROOT + "/" + graphApiVersion + "/" + phoneNumberId + "/messages");
        try {
            restClient.post()
                    .uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + accessToken)
                    .body(jsonMapper.writeValueAsString(request))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException exception) {
            // Provider exceptions can contain request/response details. Do not propagate them into
            // application logs, where they could expose a recipient or message body.
            throw new IllegalStateException("WhatsApp Cloud API delivery failed");
        }
    }

    private void validateConfiguration() {
        if (!graphApiVersion.matches("v[0-9]+\\.[0-9]+")) {
            throw new IllegalStateException("WhatsApp Cloud API graph-api-version must look like vN.N");
        }
        if (!phoneNumberId.matches("[0-9]+")) {
            throw new IllegalStateException("WhatsApp Cloud API phone-number-id must contain digits only");
        }
        if (!templateName.matches("[a-z0-9_]+")) {
            throw new IllegalStateException("WhatsApp Cloud API template-name is invalid");
        }
        if (!templateLanguage.matches("[a-z]{2,3}_[A-Z]{2,4}")) {
            throw new IllegalStateException("WhatsApp Cloud API template-language is invalid");
        }
    }

    private String require(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("WhatsApp Cloud API " + property + " must be configured when enabled");
        }
        return value;
    }

    private record CloudApiMessage(
            String messaging_product, String to, String type, Template template, String biz_opaque_callback_data) {}

    private record Template(String name, Language language, List<Component> components) {}

    private record Language(String code) {}

    private record Component(String type, List<Parameter> parameters) {}

    private record Parameter(String type, String text) {}
}
