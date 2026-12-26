package com.societix.treasury.data;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The payment aggregator's side of a payout (SOC-111): its callbacks, stored once per (provider,
 * merchant reference, event id), reconciliation cases, and hand-offs. Row-level security scopes every
 * query except the two cross-society lookups, which go through narrow database functions.
 */
@Repository
public class PayoutProviderRepository {

    public record StoredEvent(long id, byte[] digest, String outcome, String detail, UUID payoutId) {}

    public record ReconciliationCase(
            UUID id, UUID payoutId, String providerReference, long amountMinor, String reason, String status,
            Instant openedAt) {}

    private final JdbcTemplate jdbc;

    public PayoutProviderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The society of a payout, read across societies; empty for an unknown payout. */
    public Optional<UUID> societyOf(UUID payoutId) {
        return Optional.ofNullable(jdbc.queryForObject("SELECT payout_society(?)", UUID.class, payoutId));
    }

    public List<UUID> societiesWithUnsentSubmissions(UUID after, int limit) {
        return jdbc.queryForList("SELECT tenant_id FROM payout_submission_tenants(?, ?)", UUID.class, after, limit);
    }

    public Optional<StoredEvent> findEvent(String provider, String merchantRef, String eventId) {
        return jdbc.query(
                        """
                        SELECT id, digest, outcome, detail, payout_id FROM payout_provider_event
                        WHERE provider = ? AND merchant_ref = ? AND event_id = ?
                        """,
                        (result, row) -> new StoredEvent(
                                result.getLong("id"),
                                result.getBytes("digest"),
                                result.getString("outcome"),
                                result.getString("detail"),
                                result.getObject("payout_id", UUID.class)),
                        provider,
                        merchantRef,
                        eventId)
                .stream()
                .findFirst();
    }

    public long insertEvent(
            UUID tenantId, String provider, String merchantRef, String eventId, String eventType, byte[] digest,
            UUID payoutId, String outcome, String detail) {
        return jdbc.queryForObject(
                """
                INSERT INTO payout_provider_event(tenant_id, provider, merchant_ref, event_id, event_type, digest,
                    payout_id, outcome, detail)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                Long.class,
                tenantId, provider, merchantRef, eventId, eventType, digest, payoutId, outcome, detail);
    }

    public void openCase(UUID tenantId, UUID payoutId, long eventId, String providerReference, long amountMinor,
            String reason) {
        jdbc.update(
                """
                INSERT INTO payout_reconciliation_case(id, tenant_id, payout_id, provider_event_id, provider_reference,
                    amount_minor, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, payout_id, provider_reference) DO NOTHING
                """,
                UUID.randomUUID(), tenantId, payoutId, eventId, providerReference, amountMinor, reason);
    }

    public List<ReconciliationCase> cases(UUID payoutId) {
        return jdbc.query(
                """
                SELECT id, payout_id, provider_reference, amount_minor, reason, status, opened_at
                FROM payout_reconciliation_case WHERE payout_id = ? ORDER BY opened_at, id
                """,
                (result, row) -> new ReconciliationCase(
                        result.getObject("id", UUID.class),
                        result.getObject("payout_id", UUID.class),
                        result.getString("provider_reference"),
                        result.getLong("amount_minor"),
                        result.getString("reason"),
                        result.getString("status"),
                        result.getTimestamp("opened_at").toInstant()),
                payoutId);
    }

    public boolean handedOff(UUID payoutId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payout_provider_submission WHERE payout_id = ?)", Boolean.class, payoutId));
    }

    /** False if another delivery recorded the hand-off first. */
    public boolean recordHandOff(UUID tenantId, UUID payoutId, String provider, String providerPayoutId, Instant at) {
        return jdbc.update(
                """
                INSERT INTO payout_provider_submission(tenant_id, payout_id, provider, provider_payout_id, handed_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, payout_id) DO NOTHING
                """,
                tenantId, payoutId, provider, providerPayoutId, Timestamp.from(at)) == 1;
    }

    /** Submitted payouts of the current society with no hand-off, oldest first. */
    public List<UUID> unsentSubmissions(int limit) {
        return jdbc.queryForList(
                """
                SELECT payout.id FROM vendor_payout payout
                WHERE payout.status = 'SUBMITTED'
                  AND NOT EXISTS (SELECT 1 FROM payout_provider_submission submission
                                  WHERE submission.tenant_id = payout.tenant_id AND submission.payout_id = payout.id)
                ORDER BY payout.submitted_at, payout.id LIMIT ?
                """,
                UUID.class,
                limit);
    }
}
