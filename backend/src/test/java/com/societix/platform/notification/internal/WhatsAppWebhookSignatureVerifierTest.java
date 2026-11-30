package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class WhatsAppWebhookSignatureVerifierTest {

    private static final String APP_SECRET = "test-meta-app-secret";

    @Test
    void verifiesSignatureAgainstExactRawPayload() throws Exception {
        byte[] payload = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);
        WhatsAppWebhookSignatureVerifier verifier = new WhatsAppWebhookSignatureVerifier(APP_SECRET);

        assertThat(verifier.isValid(payload, signature(payload))).isTrue();
        assertThat(verifier.isValid(payload, "sha256=" + "0".repeat(64))).isFalse();
        assertThat(verifier.isValid(payload, null)).isFalse();
    }

    private String signature(byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(APP_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload));
    }
}
