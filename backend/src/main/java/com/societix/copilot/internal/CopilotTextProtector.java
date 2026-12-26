package com.societix.copilot.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts what a member typed into the copilot, and the reply they were shown, before either is stored
 * (SOC-181 part 3). AES-GCM with a random nonce, as for member phone numbers; each kind of text has its
 * own associated data, so a message ciphertext cannot be read back as a ticket draft or the other way
 * round. The key comes from {@code SOCIETIX_COPILOT_ENCRYPTION_KEY} and falls back to the phone-number
 * key when that is not set; it is never logged.
 */
@Component
public class CopilotTextProtector {

    /** What a ciphertext holds. */
    public enum Kind {
        MESSAGE("societix.copilot.message.v1"),
        TICKET_DRAFT("societix.copilot.ticket-draft.v1");

        private final byte[] associatedData;

        Kind(String associatedData) {
            this.associatedData = associatedData.getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final byte[] key;

    CopilotTextProtector(
            @Value("${societix.security.copilot-encryption-key:}") String copilotKey,
            @Value("${societix.security.phone-encryption-key:}") String phoneKey) {
        this.key = decodeKey(copilotKey == null || copilotKey.isBlank() ? phoneKey : copilotKey);
    }

    /** Whether a key is set; without one, conversations cannot be stored and the routes answer 503. */
    public boolean isConfigured() {
        return key != null;
    }

    byte[] encrypt(Kind kind, String text) {
        requireConfiguredKey();
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            SECURE_RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(kind.associatedData);
            byte[] ciphertext = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not protect copilot text", exception);
        }
    }

    String decrypt(Kind kind, byte[] encrypted) {
        requireConfiguredKey();
        if (encrypted == null || encrypted.length <= NONCE_LENGTH) {
            throw new IllegalArgumentException("Encrypted copilot text is invalid");
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(encrypted);
            byte[] nonce = new byte[NONCE_LENGTH];
            buffer.get(nonce);
            byte[] ciphertext = new byte[buffer.remaining()];
            buffer.get(ciphertext);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(kind.associatedData);
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not read protected copilot text", exception);
        }
    }

    private static byte[] decodeKey(String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encodedKey);
            if (decoded.length != 32) {
                throw new IllegalArgumentException("Copilot encryption key must decode to exactly 32 bytes");
            }
            return decoded;
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "SOCIETIX_COPILOT_ENCRYPTION_KEY must be a base64-encoded 32-byte key", exception);
        }
    }

    private void requireConfiguredKey() {
        if (key == null) {
            throw new IllegalStateException("Copilot text encryption is not configured");
        }
    }
}
