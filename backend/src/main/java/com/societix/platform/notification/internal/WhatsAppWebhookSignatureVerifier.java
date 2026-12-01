package com.societix.platform.notification.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Verifies Meta's X-Hub-Signature-256 header against the exact raw webhook request bytes. */
@Component
@ConditionalOnProperty(name = "societix.notifications.whatsapp.enabled", havingValue = "true")
class WhatsAppWebhookSignatureVerifier {

    private final byte[] appSecret;

    WhatsAppWebhookSignatureVerifier(
            @org.springframework.beans.factory.annotation.Value("${societix.notifications.whatsapp.webhook.app-secret:}")
                    String appSecret) {
        if (appSecret == null || appSecret.isBlank()) {
            throw new IllegalStateException("WhatsApp webhook app secret must be configured when enabled");
        }
        this.appSecret = appSecret.getBytes(StandardCharsets.UTF_8);
    }

    boolean isValid(byte[] payload, String signatureHeader) {
        if (payload == null || signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        try {
            byte[] supplied = HexFormat.of().parseHex(signatureHeader.substring("sha256=".length()));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret, "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(payload), supplied);
        } catch (IllegalArgumentException | java.security.GeneralSecurityException exception) {
            return false;
        }
    }
}
