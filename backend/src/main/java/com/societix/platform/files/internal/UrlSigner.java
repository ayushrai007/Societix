package com.societix.platform.files.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Signs the local storage adapter's upload and download links with HMAC-SHA256. */
@Component
class UrlSigner {

    private static final int MINIMUM_KEY_BYTES = 32;

    private final byte[] key;

    UrlSigner(@Value("${societix.files.signing-key:}") String encodedKey) {
        this.key = decode(encodedKey);
    }

    boolean isConfigured() {
        return key.length > 0;
    }

    String sign(Object... parts) {
        if (!isConfigured()) {
            // Without a key no link can be issued or honoured, so file transfer is unavailable.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "File storage is not configured");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (Object part : parts) {
                // Length-prefixed so two different part lists can never produce the same input.
                byte[] bytes = String.valueOf(part).getBytes(StandardCharsets.UTF_8);
                mac.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
                mac.update(bytes);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not sign a file link", exception);
        }
    }

    boolean matches(String signature, Object... parts) {
        return isConfigured() && signature != null && MessageDigest.isEqual(
                signature.getBytes(StandardCharsets.UTF_8), sign(parts).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] decode(String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) {
            return new byte[0];
        }
        byte[] decoded = Base64.getDecoder().decode(encodedKey.trim());
        if (decoded.length < MINIMUM_KEY_BYTES) {
            throw new IllegalStateException("societix.files.signing-key must be at least 32 bytes, Base64 encoded");
        }
        return decoded;
    }
}
