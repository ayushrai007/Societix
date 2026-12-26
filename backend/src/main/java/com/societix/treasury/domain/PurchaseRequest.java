package com.societix.treasury.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A purchase request with its lines (SOC-115). {@code revision} rises when a rejection returns it to draft. */
public record PurchaseRequest(
        UUID id,
        UUID tenantId,
        int number,
        String title,
        PurchaseRequestKind kind,
        PurchaseRequestPriority priority,
        LocalDate neededBy,
        String description,
        long estimatedMinor,
        PurchaseRequestStatus status,
        int revision,
        UUID createdBy,
        Instant createdAt,
        UUID cancelledBy,
        Instant cancelledAt,
        String cancelReason,
        long version,
        List<Line> lines) {

    public PurchaseRequest {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    public PurchaseRequest withLines(List<Line> newLines) {
        return new PurchaseRequest(id, tenantId, number, title, kind, priority, neededBy, description, estimatedMinor,
                status, revision, createdBy, createdAt, cancelledBy, cancelledAt, cancelReason, version, newLines);
    }

    /**
     * One current line. {@code id} stays the same through every edit of the draft, so quotations price
     * a line by its id; {@code lineNo} is only its position. Its estimate is {@code round(qty x
     * estRateMinor)}, half up, as the database computes it.
     */
    public record Line(
            UUID id, int lineNo, String description, BigDecimal qty, String uom, long estRateMinor,
            long estAmountMinor, String hsnSac) {

        /** Whether a quotation pricing this line must be reconfirmed after it changed to {@code other}. */
        public boolean asksForSomethingElseThan(Line other) {
            return !description.equals(other.description) || qty.compareTo(other.qty) != 0 || !uom.equals(other.uom);
        }
    }

    /** {@code round(qty x rate)}, half up, as PostgreSQL's {@code round(numeric)} does for amounts that are not negative. */
    public static long amount(BigDecimal qty, long rateMinor) {
        return qty.multiply(BigDecimal.valueOf(rateMinor)).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }
}
