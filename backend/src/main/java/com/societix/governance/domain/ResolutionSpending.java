package com.societix.governance.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * What a capex resolution proposes to spend (SOC-163): an amount from each of one or more fund accounts,
 * with each fund's balance as the database read it from the ledger when the resolution was put. The lines
 * are frozen with the resolution. A line's amount never exceeds its opening balance: a resolution that would
 * spend more than a fund held when it was put is refused, not opened.
 */
public record ResolutionSpending(long totalMinor, List<Line> lines) {

    public static final int MAX_FUNDS = 10;
    private static final byte[] TAG = "societix:resolution-spending:v1".getBytes(StandardCharsets.US_ASCII);

    /** One fund the resolution spends from, as frozen when it was put. */
    public record Line(long ledgerAccountId, String accountCode, String accountName, long amountMinor,
                       long balanceAtOpeningMinor, Instant balanceAsOf) {}

    /** What the Secretary asks for: a fund by its account code and the amount in paise. */
    public record Request(String accountCode, long amountMinor) {}

    public ResolutionSpending {
        lines = lines.stream().sorted(Comparator.comparingLong(Line::ledgerAccountId)).toList();
    }

    /**
     * SHA-256 of the tag, the resolution id, the total and, for each line in account id order, the account id,
     * the amount, the opening balance and the time it was read (epoch microseconds). Its first 16 bytes are
     * the operation id of the {@code RESOLUTION_SPENDING_FROZEN} audit entry, so the opening balances are
     * pinned in the audit chain.
     */
    public byte[] digest(UUID resolutionId) {
        ByteBuffer buffer = ByteBuffer.allocate(TAG.length + 1 + 16 + 8 + lines.size() * 32);
        buffer.put(TAG).put((byte) 0).putLong(resolutionId.getMostSignificantBits())
                .putLong(resolutionId.getLeastSignificantBits()).putLong(totalMinor);
        for (Line line : lines) {
            buffer.putLong(line.ledgerAccountId()).putLong(line.amountMinor()).putLong(line.balanceAtOpeningMinor())
                    .putLong(ChronoUnit.MICROS.between(Instant.EPOCH, line.balanceAsOf()));
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(buffer.array());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public UUID auditOperationId(UUID resolutionId) {
        return BallotCrypto.auditOperationId(digest(resolutionId));
    }
}
