package com.societix.treasury.data;

import com.societix.treasury.domain.BankRevisionStatus;
import com.societix.treasury.domain.VendorBankRevision;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Vendor bank revisions. Every query runs under the request's {@code app.tenant_id} (RLS). */
@Repository
public class VendorBankRevisionRepository {

    private static final String SELECT_COLUMNS = """
            id, tenant_id, vendor_id, account_last4, account_enc, ifsc, beneficiary_name, status,
            proposed_by, proposed_at, approved_by, approved_at, lower(valid_during) AS valid_from,
            upper(valid_during) AS valid_to, idempotency_key, version
            """;

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<VendorBankRevision> rowMapper = this::map;

    public VendorBankRevisionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insert(VendorBankRevision revision) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO vendor_bank_revision(
                            id, tenant_id, vendor_id, account_last4, account_enc, ifsc, beneficiary_name,
                            proposed_by, proposed_at, idempotency_key)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        revision.id(),
                        revision.tenantId(),
                        revision.vendorId(),
                        revision.accountLast4(),
                        revision.accountEncrypted(),
                        revision.ifsc(),
                        revision.beneficiaryName(),
                        revision.proposedBy(),
                        Timestamp.from(revision.proposedAt()),
                        revision.idempotencyKey())
                == 1;
    }

    public Optional<VendorBankRevision> findByIdempotencyKey(String idempotencyKey) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor_bank_revision WHERE idempotency_key = ?",
                idempotencyKey);
    }

    public Optional<VendorBankRevision> find(UUID vendorId, UUID revisionId) {
        return jdbcTemplate.query(
                        "SELECT " + SELECT_COLUMNS + " FROM vendor_bank_revision WHERE vendor_id = ? AND id = ?",
                        rowMapper,
                        vendorId,
                        revisionId)
                .stream()
                .findFirst();
    }

    public Optional<VendorBankRevision> findCurrent(UUID vendorId) {
        return one(
                "SELECT " + SELECT_COLUMNS + " FROM vendor_bank_revision "
                        + "WHERE vendor_id = ? AND status = 'APPROVED' AND upper_inf(valid_during)",
                vendorId);
    }

    public List<VendorBankRevision> forVendor(UUID vendorId) {
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLUMNS + " FROM vendor_bank_revision WHERE vendor_id = ? "
                        + "ORDER BY proposed_at DESC, id LIMIT 100",
                rowMapper,
                vendorId);
    }

    /** Closes the current revision's validity at {@code closedAt}. */
    public void close(VendorBankRevision current, Instant closedAt) {
        jdbcTemplate.update(
                "UPDATE vendor_bank_revision SET valid_during = tstzrange(lower(valid_during), ?, '[)') "
                        + "WHERE id = ? AND status = 'APPROVED' AND upper_inf(valid_during)",
                offset(closedAt),
                current.id());
    }

    public void approve(VendorBankRevision revision, UUID approver, Instant approvedAt) {
        jdbcTemplate.update(
                "UPDATE vendor_bank_revision SET status = 'APPROVED', approved_by = ?, approved_at = ?, "
                        + "valid_during = tstzrange(?, NULL, '[)') WHERE id = ? AND status = 'PROPOSED'",
                approver,
                offset(approvedAt),
                offset(approvedAt),
                revision.id());
    }

    private Optional<VendorBankRevision> one(String sql, Object argument) {
        return jdbcTemplate.query(sql, rowMapper, argument).stream().findFirst();
    }

    private VendorBankRevision map(ResultSet result, int rowNumber) throws SQLException {
        return new VendorBankRevision(
                result.getObject("id", UUID.class),
                result.getObject("tenant_id", UUID.class),
                result.getObject("vendor_id", UUID.class),
                result.getString("account_last4"),
                result.getBytes("account_enc"),
                result.getString("ifsc"),
                result.getString("beneficiary_name"),
                BankRevisionStatus.valueOf(result.getString("status")),
                result.getObject("proposed_by", UUID.class),
                instant(result, "proposed_at"),
                result.getObject("approved_by", UUID.class),
                instant(result, "approved_at"),
                instant(result, "valid_from"),
                instant(result, "valid_to"),
                result.getString("idempotency_key"),
                result.getLong("version"));
    }

    private static OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet result, String column) throws SQLException {
        Timestamp value = result.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
