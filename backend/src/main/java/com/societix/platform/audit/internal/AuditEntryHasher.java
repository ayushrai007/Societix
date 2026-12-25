package com.societix.platform.audit.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.UUID;

/**
 * Recomputes the entry hashes without trusting database-owned functions: version 1 is the V15 format,
 * version 2 (V32) also covers the actor membership and the record an entry names.
 */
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

    /** The V32 format: as version 1, then 0x02, the actor, the record ID, the record type and the action. */
    byte[] hashV2(byte[] previous, UUID tenant, long position, UUID operation, Instant recordedAt, String action,
                  UUID actorMembership, String resourceType, UUID resourceId) {
        long seconds = recordedAt.getEpochSecond() - POSTGRES_EPOCH_SECONDS;
        long micros = Math.addExact(Math.multiplyExact(seconds, 1_000_000), recordedAt.getNano() / 1_000);
        byte[] type = (resourceType == null ? "" : resourceType).getBytes(StandardCharsets.UTF_8);
        ByteBuffer fields = ByteBuffer.allocate(48 + 1 + 17 + 17 + 4 + type.length);
        putUuid(fields, tenant);
        fields.putLong(position);
        putUuid(fields, operation);
        fields.putLong(micros);
        fields.put((byte) 2);
        putOptionalUuid(fields, actorMembership);
        putOptionalUuid(fields, resourceId);
        fields.putInt(type.length);
        fields.put(type);
        digest.update(previous);
        digest.update(fields.array());
        return digest.digest(action.getBytes(StandardCharsets.UTF_8));
    }

    private static void putOptionalUuid(ByteBuffer buffer, UUID value) {
        if (value == null) {
            buffer.put((byte) 0).putLong(0).putLong(0);
        } else {
            buffer.put((byte) 1);
            putUuid(buffer, value);
        }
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
