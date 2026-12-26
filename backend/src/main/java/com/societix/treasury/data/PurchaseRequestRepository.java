package com.societix.treasury.data;

import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.PurchaseRequestKind;
import com.societix.treasury.domain.PurchaseRequestPriority;
import com.societix.treasury.domain.PurchaseRequestRevision;
import com.societix.treasury.domain.PurchaseRequestStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Purchase requests, their lines and their submitted revisions (SOC-115). */
@Repository
public class PurchaseRequestRepository {

    private static final String COLUMNS = """
            id, tenant_id, number, title, kind, priority, needed_by, description, estimated_minor, status,
            revision, created_by, created_at, cancelled_by, cancelled_at, cancel_reason, version
            """;
    private static final String REVISION_COLUMNS = """
            id, request_id, revision, terms::text AS terms, terms_digest, amount_minor, selected_quotation_id,
            quotation_count, min_quotations, min_quotations_setting_version, submitted_by, submitted_at,
            approval_round_id, policy_id, policy_version, outcome, decided_by, decided_at, decision_reason
            """;

    private final JdbcTemplate jdbc;

    public PurchaseRequestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The next running number of the society, under a lock held to the end of the transaction. */
    public int nextNumber(UUID tenantId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                "purchase-request-number:" + tenantId);
        Integer last = jdbc.queryForObject("SELECT max(number) FROM purchase_request", Integer.class);
        return last == null ? 1 : last + 1;
    }

    public void insert(PurchaseRequest request) {
        jdbc.update("""
                INSERT INTO purchase_request (tenant_id, id, number, title, kind, priority, needed_by, description,
                    estimated_minor, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, request.tenantId(), request.id(), request.number(), request.title(), request.kind().name(),
                request.priority().name(), request.neededBy(), request.description(), request.estimatedMinor(),
                request.createdBy(), Timestamp.from(request.createdAt()));
        insertLines(request);
    }

    /**
     * Replaces the header and lines of a draft. A line whose id is current keeps it and is updated in
     * place, a new id is inserted, and a current line left out is marked removed, never deleted. The
     * database then flags every quotation that priced a removed or changed line.
     */
    public void replaceDraft(PurchaseRequest request, List<UUID> removedLineIds, Instant at) {
        jdbc.update("""
                UPDATE purchase_request SET title = ?, kind = ?, priority = ?, needed_by = ?, description = ?,
                    estimated_minor = ?
                WHERE id = ? AND status = 'DRAFT'
                """, request.title(), request.kind().name(), request.priority().name(), request.neededBy(),
                request.description(), request.estimatedMinor(), request.id());
        for (UUID removed : removedLineIds) {
            jdbc.update("UPDATE purchase_request_line SET line_no = NULL, removed_at = ? "
                    + "WHERE request_id = ? AND id = ? AND removed_at IS NULL", Timestamp.from(at), request.id(), removed);
        }
        for (PurchaseRequest.Line line : request.lines()) {
            int updated = jdbc.update("""
                    UPDATE purchase_request_line SET line_no = ?, description = ?, qty = ?, uom = ?,
                        est_rate_minor = ?, hsn_sac = ?
                    WHERE request_id = ? AND id = ? AND removed_at IS NULL
                    """, line.lineNo(), line.description(), line.qty(), line.uom(), line.estRateMinor(),
                    line.hsnSac(), request.id(), line.id());
            if (updated == 0) {
                insertLine(request, line);
            }
        }
    }

    private void insertLines(PurchaseRequest request) {
        for (PurchaseRequest.Line line : request.lines()) {
            insertLine(request, line);
        }
    }

    private void insertLine(PurchaseRequest request, PurchaseRequest.Line line) {
        jdbc.update("""
                INSERT INTO purchase_request_line (tenant_id, id, request_id, line_no, description, qty, uom,
                    est_rate_minor, hsn_sac)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, request.tenantId(), line.id(), request.id(), line.lineNo(), line.description(), line.qty(),
                line.uom(), line.estRateMinor(), line.hsnSac());
    }

    /** A quotation changed: the request's version moves, so a submit sees every quotation change. */
    public void touchTerms(UUID requestId) {
        jdbc.update("UPDATE purchase_request SET terms_changed_at = clock_timestamp() WHERE id = ?", requestId);
    }

    public void updateStatus(UUID requestId, PurchaseRequestStatus from, PurchaseRequestStatus to) {
        int updated = jdbc.update("UPDATE purchase_request SET status = ? WHERE id = ? AND status = ?",
                to.name(), requestId, from.name());
        if (updated != 1) {
            throw new IllegalStateException("The purchase request was not " + from);
        }
    }

    /** A rejection: the request is a draft again, as the next revision. */
    public void returnToDraft(UUID requestId) {
        int updated = jdbc.update("UPDATE purchase_request SET status = 'DRAFT', revision = revision + 1 "
                + "WHERE id = ? AND status = 'SUBMITTED'", requestId);
        if (updated != 1) {
            throw new IllegalStateException("The purchase request was not submitted");
        }
    }

    public void cancel(UUID requestId, UUID actorId, Instant at, String reason) {
        jdbc.update("UPDATE purchase_request SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = ?, "
                + "cancel_reason = ? WHERE id = ? AND status <> 'CANCELLED'",
                actorId, Timestamp.from(at), reason, requestId);
    }

    public Optional<PurchaseRequest> find(UUID id) {
        return one("SELECT " + COLUMNS + " FROM purchase_request WHERE id = ?", id).map(this::withLines);
    }

    public Optional<PurchaseRequest> findForUpdate(UUID id) {
        return one("SELECT " + COLUMNS + " FROM purchase_request WHERE id = ? FOR UPDATE", id).map(this::withLines);
    }

    /** Requests newest first, optionally in one status; lines are not loaded. */
    public List<PurchaseRequest> page(PurchaseRequestStatus status, int offset, int limit) {
        String filter = status == null ? null : status.name();
        return jdbc.query("SELECT " + COLUMNS + " FROM purchase_request WHERE (?::text IS NULL OR status = ?::text) "
                + "ORDER BY created_at DESC, id OFFSET ? LIMIT ?", (row, index) -> map(row), filter, filter, offset,
                limit);
    }

    // ---- revisions -----------------------------------------------------------------------------------

    public void insertRevision(UUID tenantId, PurchaseRequestRevision revision) {
        jdbc.update("""
                INSERT INTO purchase_request_revision (tenant_id, id, request_id, revision, terms, terms_digest,
                    amount_minor, selected_quotation_id, quotation_count, min_quotations,
                    min_quotations_setting_version, submitted_by, submitted_at, approval_round_id, policy_id,
                    policy_version)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, revision.id(), revision.requestId(), revision.revision(), revision.termsJson(),
                revision.termsDigest(), revision.amountMinor(), revision.selectedQuotationId(),
                revision.quotationCount(), revision.minQuotations(), revision.minQuotationsSettingVersion(),
                revision.submittedBy(), Timestamp.from(revision.submittedAt()), revision.approvalRoundId(),
                revision.policyId(), revision.policyVersion());
    }

    public void decideRevision(UUID revisionId, PurchaseRequestRevision.Outcome outcome, UUID decidedBy, Instant at,
            String reason) {
        int updated = jdbc.update("UPDATE purchase_request_revision SET outcome = ?, decided_by = ?, decided_at = ?, "
                + "decision_reason = ? WHERE id = ? AND outcome = 'PENDING'",
                outcome.name(), decidedBy, Timestamp.from(at), reason, revisionId);
        if (updated != 1) {
            throw new IllegalStateException("The revision was already decided");
        }
    }

    public Optional<PurchaseRequestRevision> pendingRevision(UUID requestId) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_request_revision "
                        + "WHERE request_id = ? AND outcome = 'PENDING'", (row, index) -> mapRevision(row), requestId)
                .stream().findFirst();
    }

    public Optional<PurchaseRequestRevision> revision(UUID requestId, int revision) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_request_revision "
                        + "WHERE request_id = ? AND revision = ?", (row, index) -> mapRevision(row), requestId, revision)
                .stream().findFirst();
    }

    public List<PurchaseRequestRevision> revisions(UUID requestId) {
        return jdbc.query("SELECT " + REVISION_COLUMNS + " FROM purchase_request_revision WHERE request_id = ? "
                + "ORDER BY revision", (row, index) -> mapRevision(row), requestId);
    }

    // ---- mapping -------------------------------------------------------------------------------------

    private Optional<PurchaseRequest> one(String sql, UUID id) {
        return jdbc.query(sql, (row, index) -> map(row), id).stream().findFirst();
    }

    private PurchaseRequest withLines(PurchaseRequest request) {
        return request.withLines(jdbc.query("""
                SELECT id, line_no, description, qty, uom, est_rate_minor, est_amount_minor, hsn_sac
                FROM purchase_request_line WHERE request_id = ? AND removed_at IS NULL ORDER BY line_no
                """, (row, index) -> new PurchaseRequest.Line(row.getObject("id", UUID.class), row.getInt("line_no"),
                row.getString("description"),
                row.getBigDecimal("qty"), row.getString("uom"), row.getLong("est_rate_minor"),
                row.getLong("est_amount_minor"), row.getString("hsn_sac")), request.id()));
    }

    private static PurchaseRequest map(ResultSet row) throws SQLException {
        return new PurchaseRequest(
                row.getObject("id", UUID.class),
                row.getObject("tenant_id", UUID.class),
                row.getInt("number"),
                row.getString("title"),
                PurchaseRequestKind.valueOf(row.getString("kind")),
                PurchaseRequestPriority.valueOf(row.getString("priority")),
                row.getObject("needed_by", LocalDate.class),
                row.getString("description"),
                row.getLong("estimated_minor"),
                PurchaseRequestStatus.valueOf(row.getString("status")),
                row.getInt("revision"),
                row.getObject("created_by", UUID.class),
                instant(row, "created_at"),
                row.getObject("cancelled_by", UUID.class),
                instant(row, "cancelled_at"),
                row.getString("cancel_reason"),
                row.getLong("version"),
                List.of());
    }

    private static PurchaseRequestRevision mapRevision(ResultSet row) throws SQLException {
        return new PurchaseRequestRevision(
                row.getObject("id", UUID.class),
                row.getObject("request_id", UUID.class),
                row.getInt("revision"),
                row.getString("terms"),
                row.getString("terms_digest"),
                row.getLong("amount_minor"),
                row.getObject("selected_quotation_id", UUID.class),
                row.getInt("quotation_count"),
                row.getInt("min_quotations"),
                row.getLong("min_quotations_setting_version"),
                row.getObject("submitted_by", UUID.class),
                instant(row, "submitted_at"),
                row.getObject("approval_round_id", UUID.class),
                row.getObject("policy_id", UUID.class),
                row.getInt("policy_version"),
                PurchaseRequestRevision.Outcome.valueOf(row.getString("outcome")),
                row.getObject("decided_by", UUID.class),
                instant(row, "decided_at"),
                row.getString("decision_reason"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
