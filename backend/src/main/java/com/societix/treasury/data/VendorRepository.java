package com.societix.treasury.data;

import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorStatus;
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

/** Vendor master rows. Every query runs under the request's {@code app.tenant_id} (RLS). */
@Repository
public class VendorRepository {

    private static final String SELECT_COLUMNS = """
            id, tenant_id, legal_name, display_name, gstin, pan_enc, tds_section_default, msme_udyam,
            category, status, payable_account_id, version, created_by, idempotency_key, created_at, updated_at
            """;

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<Vendor> rowMapper = this::map;

    public VendorRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** The create request as first sent: a fingerprint of its fields and its encrypted PAN. */
    public record CreateRequest(String sha256, byte[] panEncrypted) {}

    /**
     * Inserts a vendor created through the API, with its create request kept apart from the fields so
     * a replay can be matched after later edits.
     */
    public boolean insert(Vendor vendor, String createRequestSha256) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO vendor(
                            id, tenant_id, legal_name, display_name, gstin, pan_enc, tds_section_default,
                            msme_udyam, category, status, payable_account_id, version, created_by,
                            idempotency_key, create_request_sha256, create_pan_enc, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """,
                        vendor.id(),
                        vendor.tenantId(),
                        vendor.legalName(),
                        vendor.displayName(),
                        vendor.gstin(),
                        vendor.panEncrypted(),
                        vendor.tdsSectionDefault(),
                        vendor.msmeUdyam(),
                        vendor.category(),
                        vendor.status().name(),
                        vendor.payableAccountId(),
                        vendor.version(),
                        vendor.createdBy(),
                        vendor.idempotencyKey(),
                        createRequestSha256,
                        vendor.panEncrypted(),
                        Timestamp.from(vendor.createdAt()),
                        Timestamp.from(vendor.updatedAt()))
                == 1;
    }

    public Optional<CreateRequest> createRequest(UUID id) {
        return jdbcTemplate.query(
                        "SELECT create_request_sha256, create_pan_enc FROM vendor WHERE id = ? AND create_request_sha256 IS NOT NULL",
                        (rs, row) -> new CreateRequest(rs.getString(1), rs.getBytes(2)),
                        id)
                .stream()
                .findFirst();
    }

    public Optional<Vendor> find(UUID id) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor WHERE id = ?", id);
    }

    public Optional<Vendor> findForUpdate(UUID id) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor WHERE id = ? FOR UPDATE", id);
    }

    /**
     * Takes a share lock on the vendor. Payout approval and submission hold it while they read the
     * vendor's current bank account; bank-account approval holds the vendor's update lock, so the two
     * never interleave. Lock order everywhere: vendor, then payout.
     */
    public boolean lockForPayoutDecision(UUID id) {
        return !jdbcTemplate.queryForList("SELECT id FROM vendor WHERE id = ? FOR SHARE", UUID.class, id).isEmpty();
    }

    public Optional<Vendor> findByIdempotencyKey(String idempotencyKey) {
        return one("SELECT " + SELECT_COLUMNS + " FROM vendor WHERE idempotency_key = ?", idempotencyKey);
    }

    public boolean gstinUsedByAnother(String gstin, UUID exceptId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM vendor WHERE gstin = ? AND id IS DISTINCT FROM ?)",
                Boolean.class,
                gstin,
                exceptId));
    }

    public List<Vendor> page(VendorStatus status, int page, int size) {
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLUMNS + " FROM vendor WHERE (?::text IS NULL OR status = ?::text) "
                        + "ORDER BY display_name, id LIMIT ? OFFSET ?",
                rowMapper,
                status == null ? null : status.name(),
                status == null ? null : status.name(),
                size,
                (long) page * size);
    }

    public long count(VendorStatus status) {
        Long total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM vendor WHERE (?::text IS NULL OR status = ?::text)",
                Long.class,
                status == null ? null : status.name(),
                status == null ? null : status.name());
        return total == null ? 0 : total;
    }

    /** Writes the new state only if the row is still at {@code expectedVersion}. */
    public boolean update(Vendor vendor, long expectedVersion) {
        return jdbcTemplate.update(
                        """
                        UPDATE vendor
                        SET legal_name = ?, display_name = ?, gstin = ?, pan_enc = ?, tds_section_default = ?,
                            msme_udyam = ?, category = ?, status = ?, payable_account_id = ?, version = ?,
                            updated_at = ?
                        WHERE id = ? AND version = ?
                        """,
                        vendor.legalName(),
                        vendor.displayName(),
                        vendor.gstin(),
                        vendor.panEncrypted(),
                        vendor.tdsSectionDefault(),
                        vendor.msmeUdyam(),
                        vendor.category(),
                        vendor.status().name(),
                        vendor.payableAccountId(),
                        vendor.version(),
                        Timestamp.from(vendor.updatedAt()),
                        vendor.id(),
                        expectedVersion)
                == 1;
    }

    /** True when the account exists in this society, is active, and is a liability (a payable). */
    public boolean isPayableAccount(long accountId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ledger_account WHERE id = ? AND type = 'LIABILITY' AND active)",
                Boolean.class,
                accountId));
    }

    private Optional<Vendor> one(String sql, Object argument) {
        return jdbcTemplate.query(sql, rowMapper, argument).stream().findFirst();
    }

    private Vendor map(ResultSet result, int rowNumber) throws SQLException {
        return new Vendor(
                result.getObject("id", UUID.class),
                result.getObject("tenant_id", UUID.class),
                result.getString("legal_name"),
                result.getString("display_name"),
                result.getString("gstin"),
                result.getBytes("pan_enc"),
                result.getString("tds_section_default"),
                result.getString("msme_udyam"),
                result.getString("category"),
                VendorStatus.valueOf(result.getString("status")),
                result.getObject("payable_account_id", Long.class),
                result.getLong("version"),
                result.getObject("created_by", UUID.class),
                result.getString("idempotency_key"),
                instant(result, "created_at"),
                instant(result, "updated_at"));
    }

    private static Instant instant(ResultSet result, String column) throws SQLException {
        Timestamp value = result.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
