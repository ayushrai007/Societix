package com.societix.platform.notification.internal;

import com.societix.platform.notification.NotificationDeliveryException;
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
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Sends an approved two-variable WhatsApp template through Meta's Cloud API. */
@Component
@ConditionalOnProperty(name = "societix.notifications.whatsapp.enabled", havingValue = "true")
class WhatsAppCloudApiGateway implements WhatsAppGateway {

    private static final String GRAPH_API_ROOT = "https://graph.facebook.com";
    private final ResidentContactResolver contactResolver;
    private final WhatsAppDeliveryStateStore deliveryStateStore;
    private final RestClient restClient;
    private final JsonMapper jsonMapper;
    private final String graphApiVersion;
    private final String phoneNumberId;
    private final String accessToken;
    private final String templateName;
    private final String templateLanguage;

    WhatsAppCloudApiGateway(
            ResidentContactResolver contactResolver,
            WhatsAppDeliveryStateStore deliveryStateStore,
            JsonMapper jsonMapper,
            RestClient whatsappRestClient,
            @Value("${societix.notifications.whatsapp.graph-api-version:}") String graphApiVersion,
            @Value("${societix.notifications.whatsapp.phone-number-id:}") String phoneNumberId,
            @Value("${societix.notifications.whatsapp.access-token:}") String accessToken,
            @Value("${societix.notifications.whatsapp.template-name:}") String templateName,
            @Value("${societix.notifications.whatsapp.template-language:}") String templateLanguage) {
        this.contactResolver = contactResolver;
        this.deliveryStateStore = deliveryStateStore;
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
        var existingState = deliveryStateStore.findState(societyId, eventId);
        if (existingState.isPresent()) {
            WhatsAppDeliveryState existing = existingState.get();
            if (existing.isResolved()) {
                return;
            }
            if (existing != WhatsAppDeliveryState.RETRYABLE) {
                throw new IllegalStateException(
                        "WhatsApp delivery is awaiting provider status; duplicate send suppressed");
            }
        }

        // Do local validation before persisting SUBMITTING; contact-resolution failures have not
        // called Meta and must remain retryable rather than becoming ambiguous submissions.
        String recipient;
        try {
            recipient = contactResolver.resolveWhatsAppNumber(societyId, residentId);
        } catch (RuntimeException ignored) {
            throw new NotificationDeliveryException("Resident WhatsApp contact could not be resolved", false);
        }
        if (recipient == null || !recipient.matches("\\+[1-9][0-9]{7,14}")) {
            throw new NotificationDeliveryException("Resident WhatsApp contact is missing or invalid", false);
        }

        WhatsAppDeliveryStateStore.SubmissionDecision decision =
                deliveryStateStore.beginSubmission(societyId, eventId);
        if (decision == WhatsAppDeliveryStateStore.SubmissionDecision.ALREADY_RESOLVED) {
            return;
        }
        if (decision == WhatsAppDeliveryStateStore.SubmissionDecision.WAIT_FOR_PROVIDER_STATUS) {
            throw new IllegalStateException("WhatsApp delivery is awaiting provider status; duplicate send suppressed");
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
                societyId + ":" + eventId);
        URI endpoint = URI.create(GRAPH_API_ROOT + "/" + graphApiVersion + "/" + phoneNumberId + "/messages");
        try {
            String responseBody = restClient.post()
                    .uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + accessToken)
                    .body(jsonMapper.writeValueAsString(request))
                    .retrieve()
                    .body(String.class);
            deliveryStateStore.markAccepted(societyId, eventId, providerMessageId(responseBody));
        } catch (RestClientResponseException exception) {
            if (isDefinitiveRejection(exception)) {
                deliveryStateStore.markRetryable(societyId, eventId);
                throw new NotificationDeliveryException(
                        "WhatsApp Cloud API rejected the message", false, exception.getStatusCode().value() == 429);
            }
            // Only known Graph API rejection statuses are safe to retry. Timeouts, unusual 4xx
            // responses, and 5xx responses may follow provider acceptance; keep SUBMITTING and
            // wait for the signed status callback instead of risking a duplicate send.
            throw new NotificationDeliveryException("WhatsApp Cloud API delivery outcome is unknown", true);
        } catch (RestClientException exception) {
            // Provider exceptions can contain request/response details. Do not propagate them into
            // application logs. SUBMITTING remains durable so an outbox retry cannot duplicate a
            // request whose response was lost; a signed provider status callback resolves it.
            throw new NotificationDeliveryException("WhatsApp Cloud API delivery outcome is unknown", true);
        } catch (JacksonException exception) {
            // The POST may already have been accepted even if its response cannot be decoded.
            // Preserve SUBMITTING and suppress any retry until a callback resolves the outcome.
            throw new NotificationDeliveryException("WhatsApp Cloud API delivery outcome is unknown", true);
        }
    }

    private String providerMessageId(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new IllegalStateException("WhatsApp Cloud API response did not include a message id");
        }
        try {
            JsonNode response = jsonMapper.readTree(responseBody);
            String messageId = response.path("messages").path(0).path("id").asString();
            if (messageId == null || messageId.isBlank()) {
                throw new NotificationDeliveryException("WhatsApp Cloud API delivery outcome is unknown", true);
            }
            return messageId;
        } catch (JacksonException exception) {
            throw new NotificationDeliveryException("WhatsApp Cloud API delivery outcome is unknown", true);
        }
    }

    private boolean isDefinitiveRejection(RestClientResponseException exception) {
        return switch (exception.getStatusCode().value()) {
            case 400, 401, 403, 404, 422, 429 -> true;
            default -> false;
        };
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
