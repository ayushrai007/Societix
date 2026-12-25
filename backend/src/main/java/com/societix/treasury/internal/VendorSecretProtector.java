package com.societix.treasury.internal;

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
 * Encrypts vendor PANs and bank account numbers with AES-GCM before they are stored (SOC-112).
 *
 * <p>Each kind of secret has its own associated data, so a PAN ciphertext cannot be passed off as an
 * account number. The key comes from {@code SOCIETIX_VENDOR_ENCRYPTION_KEY} and falls back to the
 * phone-number key when that is not set.
 */
@Component
class VendorSecretProtector {

    enum Kind {
        PAN("societix.treasury.vendor.pan.v1"),
        BANK_ACCOUNT("societix.treasury.vendor.bank-account.v1");

        private final byte[] associatedData;

        Kind(String associatedData) {
            this.associatedData = associatedData.getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final byte[] key;

    VendorSecretProtector(
            @Value("${societix.security.vendor-encryption-key:}") String vendorKey,
            @Value("${societix.security.phone-encryption-key:}") String phoneKey) {
        this.key = decodeKey(vendorKey == null || vendorKey.isBlank() ? phoneKey : vendorKey);
    }

    boolean isConfigured() {
        return key != null;
    }

    byte[] encrypt(Kind kind, String value) {
        requireConfiguredKey();
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            SECURE_RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(kind.associatedData);
            byte[] ciphertext = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not protect vendor data", exception);
        }
    }

    String decrypt(Kind kind, byte[] encrypted) {
        requireConfiguredKey();
        if (encrypted == null || encrypted.length <= NONCE_LENGTH) {
            throw new IllegalArgumentException("Encrypted vendor data is invalid");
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
            throw new IllegalStateException("Could not read protected vendor data", exception);
        }
    }

    private void requireConfiguredKey() {
        if (key == null) {
            throw new IllegalStateException("Vendor data encryption is not configured");
        }
    }

    private static byte[] decodeKey(String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) {
            return null;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("SOCIETIX_VENDOR_ENCRYPTION_KEY must be a base64-encoded 32-byte key", exception);
        }
        if (decoded.length != 32) {
            throw new IllegalArgumentException("SOCIETIX_VENDOR_ENCRYPTION_KEY must be a base64-encoded 32-byte key");
        }
        return decoded;
    }
}
