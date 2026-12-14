package com.societix.platform.notification.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Receives signed Meta delivery callbacks to reconcile ambiguous Cloud API submissions. */
@RestController
@RequestMapping("/webhooks/whatsapp")
@ConditionalOnProperty(name = "societix.notifications.whatsapp.enabled", havingValue = "true")
class WhatsAppStatusWebhookController {

    private final WhatsAppWebhookSignatureVerifier signatureVerifier;
    private final WhatsAppDeliveryStateStore deliveryStateStore;
    private final NotificationFallbackDispatcher fallbackDispatcher;
    private final JsonMapper jsonMapper;
    private final byte[] verifyToken;

    WhatsAppStatusWebhookController(
            WhatsAppWebhookSignatureVerifier signatureVerifier,
            WhatsAppDeliveryStateStore deliveryStateStore,
            NotificationFallbackDispatcher fallbackDispatcher,
            JsonMapper jsonMapper,
            @Value("${societix.notifications.whatsapp.webhook.verify-token:}") String verifyToken) {
        if (verifyToken == null || verifyToken.isBlank()) {
            throw new IllegalStateException("WhatsApp webhook verify token must be configured when enabled");
        }
        this.signatureVerifier = signatureVerifier;
        this.deliveryStateStore = deliveryStateStore;
        this.fallbackDispatcher = fallbackDispatcher;
        this.jsonMapper = jsonMapper;
        this.verifyToken = verifyToken.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping
    ResponseEntity<String> verify(
            @RequestParam(name = "hub.mode", required = false) String mode,
            @RequestParam(name = "hub.verify_token", required = false) String suppliedToken,
            @RequestParam(name = "hub.challenge", required = false) String challenge) {
        if (!"subscribe".equals(mode)
                || suppliedToken == null
                || challenge == null
                || !MessageDigest.isEqual(verifyToken, suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(challenge);
    }

    @PostMapping
    ResponseEntity<Void> receive(
            @RequestBody byte[] payload,
            @RequestHeader(name = "X-Hub-Signature-256", required = false) String signature) {
        if (!signatureVerifier.isValid(payload, signature)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        reconcileStatuses(payload);
        return ResponseEntity.ok().build();
    }

    private void reconcileStatuses(byte[] payload) {
        try {
            JsonNode root = jsonMapper.readTree(payload);
            root.path("entry").forEach(entry -> entry.path("changes").forEach(change -> change
                    .path("value")
                    .path("statuses")
                    .forEach(status -> record(status))));
        } catch (JacksonException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid WhatsApp status callback");
        }
    }

    private void record(JsonNode status) {
        String opaqueData = status.path("biz_opaque_callback_data").asString();
        String providerMessageId = status.path("id").asString();
        String providerStatus = status.path("status").asString();
        if (opaqueData == null || providerMessageId == null || providerStatus == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Incomplete WhatsApp status callback");
        }
        String[] identifiers = opaqueData.split(":", -1);
        if (identifiers.length != 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid WhatsApp status correlation data");
        }
        try {
            deliveryStateStore.recordProviderStatus(
                    UUID.fromString(identifiers[0]), UUID.fromString(identifiers[1]), providerMessageId, providerStatus);
            if ("failed".equals(providerStatus)) {
                fallbackDispatcher.fallbackAfterWhatsAppFailure(
                        UUID.fromString(identifiers[0]), UUID.fromString(identifiers[1]));
            }
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid WhatsApp status callback");
        }
    }
}
