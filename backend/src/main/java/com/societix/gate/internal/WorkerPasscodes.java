package com.societix.gate.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Generates worker gate passcodes and turns one into its stored form. A passcode is six digits, so a
 * plain hash could be reversed by trying every value; it is stored as an HMAC under a server key.
 */
@Component
class WorkerPasscodes {

    private static final int MINIMUM_KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;

    WorkerPasscodes(@Value("${societix.gate.passcode-key:}") String encodedKey) {
        this.key = decode(encodedKey);
    }

    String generate() {
        return String.format("%06d", RANDOM.nextInt(1_000_000));
    }

    /** Salted with the society, so the same passcode in two societies gives unrelated values. */
    String hash(UUID tenant, String passcode) {
        if (key.length == 0) {
            // Without a key no passcode can be issued or checked.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Worker passcodes are not configured");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((tenant + ":" + passcode).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not hash a worker passcode", exception);
        }
    }

    private static byte[] decode(String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) {
            return new byte[0];
        }
        byte[] decoded = Base64.getDecoder().decode(encodedKey.trim());
        if (decoded.length < MINIMUM_KEY_BYTES) {
            throw new IllegalStateException("societix.gate.passcode-key must be at least 32 bytes, Base64 encoded");
        }
        return decoded;
    }
}
