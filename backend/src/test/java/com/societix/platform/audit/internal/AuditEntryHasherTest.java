package com.societix.platform.audit.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AuditEntryHasherTest {

    @Test
    void v15HashMatchesTheKnownBinaryVector() {
        var hex = HexFormat.of();
        byte[] previous = hex.parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] hash = new AuditEntryHasher().hash(previous,
                UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"), 42,
                UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00"),
                Instant.parse("1999-12-31T23:59:59.123456Z"), "DATA_DELETED");
        assertThat(hex.formatHex(hash))
                .isEqualTo("f8d9cf48436b6ec66e7ff59b3c35839b896d61a13ace83349de78392baf4176c");
    }
}
