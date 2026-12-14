package com.societix.platform.audit.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.UUID;

/** Recomputes the V15 wire format without trusting database-owned functions. */
final class AuditEntryHasher {

    private static final long POSTGRES_EPOCH_SECONDS = 946_684_800L;
    private final MessageDigest digest = sha256();

    byte[] hash(byte[] previous, UUID tenant, long position, UUID operation, Instant recordedAt, String action) {
        long seconds = recordedAt.getEpochSecond() - POSTGRES_EPOCH_SECONDS;
        long micros = Math.addExact(Math.multiplyExact(seconds, 1_000_000), recordedAt.getNano() / 1_000);
        ByteBuffer fields = ByteBuffer.allocate(48);
        putUuid(fields, tenant);
        fields.putLong(position);
        putUuid(fields, operation);
        fields.putLong(micros);
        digest.update(previous);
        digest.update(fields.array());
        return digest.digest(action.getBytes(StandardCharsets.UTF_8));
    }

    private static void putUuid(ByteBuffer buffer, UUID value) {
        buffer.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java runtime does not provide SHA-256", impossible);
        }
    }
}
