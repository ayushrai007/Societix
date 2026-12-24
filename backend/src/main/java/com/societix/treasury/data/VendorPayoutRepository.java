package com.societix.treasury.data;

import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.VendorPayout;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class VendorPayoutRepository {

    private static final String SELECT_COLUMNS = """
            id, tenant_id, vendor_id, vendor_reference, payout_date, base_amount_minor,
            gst_input_tax_minor, tds_withheld_minor, net_amount_minor, status,
            maker_id, checker_id, vendor_bank_revision_id, ledger_transaction_id, idempotency_key,
            requested_at, approved_at, submitted_at, provider_reference, executed_at, version
            """;

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<VendorPayout> rowMapper = this::map;

    public VendorPayoutRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insert(VendorPayout payout) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO vendor_payout(
                            id, tenant_id, vendor_id, vendor_reference, payout_date, base_amount_minor,
                            gst_input_tax_minor, tds_withheld_minor, maker_id, idempotency_key,
                            requested_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        payout.id(),
                        payout.tenantId(),
                        payout.vendorId(),
                        payout.vendorReference(),
                        payout.payoutDate(),
                        payout.baseAmountMinor(),
                        payout.gstInputTaxMinor(),
                        payout.tdsWithheldMinor(),
                        payout.makerId(),
                        payout.idempotencyKey(),
                        timestamp(payout.requestedAt()))
                == 1;
    }

    public Optional<VendorPayout> findByIdempotencyKey(String idempotencyKey) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor_payout WHERE idempotency_key = ?", idempotencyKey);
    }

    /** The payout's vendor, read without a lock so the caller can lock the vendor first. */
    public Optional<UUID> vendorIdOf(UUID payoutId) {
        return jdbcTemplate.queryForList("SELECT vendor_id FROM vendor_payout WHERE id = ?", UUID.class, payoutId)
                .stream()
                .findFirst();
    }

    public Optional<VendorPayout> findForUpdate(UUID payoutId) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor_payout WHERE id = ? FOR UPDATE", payoutId);
    }

    public void saveApproval(VendorPayout payout) {
        markUpgradedWriter();
        jdbcTemplate.update(
                """
                UPDATE vendor_payout
                SET status = 'APPROVED', checker_id = ?, vendor_bank_revision_id = ?, approved_at = ?
                WHERE id = ? AND status = 'REQUESTED'
                """,
                payout.checkerId(),
                payout.vendorBankRevisionId(),
                timestamp(payout.approvedAt()),
                payout.id());
    }

    public void saveSubmission(VendorPayout payout) {
        markUpgradedWriter();
        jdbcTemplate.update(
                """
                UPDATE vendor_payout
                SET status = 'SUBMITTED', submitted_at = ?
                WHERE id = ? AND status = 'APPROVED'
                """,
                timestamp(payout.submittedAt()),
                payout.id());
    }

    /**
     * SOC-112 rollout boundary: V23's transition trigger accepts a payout approval or submission only
     * from a transaction that names the upgraded app, so a pre-V23 instance cannot make either
     * decision during a rolling deploy or after an app-only rollback.
     */
    private void markUpgradedWriter() {
        jdbcTemplate.queryForObject("SELECT set_config('societix.payout_writer', 'v23', true)", String.class);
    }

    public void saveExecution(VendorPayout payout) {
        jdbcTemplate.update(
                """
                UPDATE vendor_payout
                SET status = 'EXECUTED', ledger_transaction_id = ?, provider_reference = ?, executed_at = ?
                WHERE id = ? AND status = 'SUBMITTED'
                """,
                payout.ledgerTransactionId(),
                payout.providerReference(),
                timestamp(payout.executedAt()),
                payout.id());
    }

    /**
     * Sends every approved, not yet submitted payout of the vendor back to {@code REQUESTED}, because
     * the bank account its checker approved is no longer current (SOC-112).
     */
    public List<VendorPayout> revokeApprovals(UUID vendorId) {
        return jdbcTemplate.query(
                "UPDATE vendor_payout SET status = 'REQUESTED', checker_id = NULL, approved_at = NULL, "
                        + "vendor_bank_revision_id = NULL WHERE vendor_id = ? AND status = 'APPROVED' "
                        + "RETURNING " + SELECT_COLUMNS,
                rowMapper,
                vendorId);
    }

    public boolean hasAction(UUID payoutId, String action, String idempotencyKey) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payout_action WHERE payout_id = ? AND action = ? AND idempotency_key = ?)",
                Boolean.class,
                payoutId,
                action,
                idempotencyKey));
    }

    /**
     * Whether this key approved, or repeated, the payout's current approval: an {@code APPROVED} or
     * {@code APPROVAL_REPEATED} row no older than the latest {@code APPROVED} row.
     */
    public boolean acceptedForCurrentApproval(UUID payoutId, String idempotencyKey) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM payout_action
                    WHERE payout_id = ? AND idempotency_key = ? AND action IN ('APPROVED', 'APPROVAL_REPEATED')
                      AND id >= (SELECT max(id) FROM payout_action WHERE payout_id = ? AND action = 'APPROVED'))
                """,
                Boolean.class,
                payoutId,
                idempotencyKey,
                payoutId));
    }

    /** Whether this key was ever accepted for an approval of the payout, current or revoked. */
    public boolean acceptedForAnyApproval(UUID payoutId, String idempotencyKey) {
        return hasAction(payoutId, "APPROVED", idempotencyKey) || hasAction(payoutId, "APPROVAL_REPEATED", idempotencyKey);
    }

    public void appendAction(VendorPayout payout, String action, UUID actorId, String idempotencyKey, Instant actedAt) {
        jdbcTemplate.update(
                """
                INSERT INTO payout_action(tenant_id, payout_id, action, actor_id, idempotency_key, acted_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                payout.tenantId(),
                payout.id(),
                action,
                actorId,
                idempotencyKey,
                timestamp(actedAt));
    }

    /** Payouts requested, approved or submitted but not yet executed, oldest first. */
    public List<VendorPayout> notExecuted() {
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLUMNS + " FROM vendor_payout WHERE status <> 'EXECUTED' ORDER BY requested_at, id",
                rowMapper);
    }

    private Optional<VendorPayout> one(String sql, Object argument) {
        List<VendorPayout> payouts = jdbcTemplate.query(sql, rowMapper, argument);
        return payouts.stream().findFirst();
    }

    private VendorPayout map(ResultSet result, int rowNumber) throws SQLException {
        return new VendorPayout(
                result.getObject("id", UUID.class),
                result.getObject("tenant_id", UUID.class),
                result.getObject("vendor_id", UUID.class),
                result.getString("vendor_reference"),
                result.getObject("payout_date", java.time.LocalDate.class),
                result.getLong("base_amount_minor"),
                result.getLong("gst_input_tax_minor"),
                result.getLong("tds_withheld_minor"),
                result.getLong("net_amount_minor"),
                PayoutStatus.valueOf(result.getString("status")),
                result.getObject("maker_id", UUID.class),
                result.getObject("checker_id", UUID.class),
                result.getObject("vendor_bank_revision_id", UUID.class),
                result.getObject("ledger_transaction_id", UUID.class),
                result.getString("idempotency_key"),
                result.getTimestamp("requested_at").toInstant(),
                instant(result, "approved_at"),
                instant(result, "submitted_at"),
                result.getString("provider_reference"),
                instant(result, "executed_at"),
                result.getLong("version"));
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private Instant instant(ResultSet result, String column) throws SQLException {
        var value = result.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
