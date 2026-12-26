package com.societix.privacy.internal;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.identity.domain.TenantSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Erases a former member's personal data (SOC-143) and records that it did.
 *
 * <p>What is erased: the member's name, email and name verification in this society; the files they
 * uploaded as ticket photos and move documents; and, when this was their last society, the phone
 * number and sign-in id of their login account. What is kept: books of account, votes, gate and
 * audit records, which now point at a membership with no name. See docs/privacy/data-map.md.
 *
 * <p>Every step can be applied twice with the same result, so a deletion record can be replayed
 * after the database is restored from a backup taken before the erasure.
 */
@Service
public class Erasure {

    static final String ERASED_NAME = "Erased member";
    /** Files that are about the member. Bills, contracts and society documents are the society's. */
    static final Set<FilePurpose> PERSONAL_FILES = Set.of(FilePurpose.TICKET_PHOTO, FilePurpose.MOVE_DOCUMENT);

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final StoredFiles files;
    private final AuditLog audit;
    private final DataRights rights;

    Erasure(JdbcTemplate jdbc, TenantSql tenantSql, StoredFiles files, AuditLog audit, DataRights rights) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.files = files;
        this.audit = audit;
        this.rights = rights;
    }

    /** A deletion record as it is exported and replayed. It holds ids and times only. */
    public record DeletionRecord(Long seq, UUID tenantId, UUID id, UUID requestId, UUID membershipId,
                                 UUID identityId, boolean identityErased, Instant erasedAt) {}

    public enum Replayed { APPLIED, ALREADY_RECORDED, MEMBERSHIP_NOT_FOUND }

    /** The approved erasure requests of one society that the job has not carried out yet. */
    @Transactional(readOnly = true)
    public List<UUID> approved(UUID tenant) {
        tenantSql.setTenant(tenant);
        return jdbc.queryForList("SELECT id FROM data_rights_request WHERE tenant_id = ? AND kind = 'ERASURE'"
                + " AND status = 'APPROVED' ORDER BY due_on, id", UUID.class, tenant);
    }

    /**
     * Carries out one approved erasure and completes its request, in one transaction. A request that
     * is no longer APPROVED is left alone, so a second run does nothing. If the person became a member
     * again after the approval, nothing is erased and the request is rejected with the reason.
     */
    @Transactional
    public void carryOut(UUID tenant, UUID request) {
        tenantSql.setTenant(tenant);
        List<UUID> membership = jdbc.queryForList("SELECT membership_id FROM data_rights_request WHERE tenant_id = ?"
                + " AND id = ? AND kind = 'ERASURE' AND status = 'APPROVED' FOR UPDATE", UUID.class, tenant, request);
        if (membership.isEmpty()) {
            return;
        }
        UUID member = membership.getFirst();
        if (rights.stillAMember(tenant, member)) {
            finish(tenant, request, "REJECTED", "Not erased: the person became a member again after the approval");
            return;
        }
        UUID identity = identityOf(tenant, member);
        boolean lastSociety = !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT identity_has_other_membership(?, ?)", Boolean.class, identity, tenant));
        apply(tenant, member, identity, lastSociety);
        UUID deletionId = UUID.randomUUID();
        jdbc.update("INSERT INTO deletion_record (tenant_id, id, request_id, membership_id, identity_id,"
                + " identity_erased, erased_at) VALUES (?, ?, ?, ?, ?, ?, clock_timestamp())", tenant, deletionId, request,
                member, identity, lastSociety);
        audit.append(tenant, AuditLog.Action.DATA_DELETED, deletionId, "society_membership", member);
        finish(tenant, request, "COMPLETED", lastSociety
                ? "Personal data erased, including the login account"
                : "Personal data erased in this society. The login account is kept because the person is a member"
                        + " of another society");
    }

    /**
     * Applies a deletion record again, for a database restored from a backup taken before the erasure.
     * Safe to run on a database that already has the erasure.
     */
    @Transactional
    public Replayed replay(DeletionRecord deletion) {
        tenantSql.setTenant(deletion.tenantId());
        if (jdbc.queryForList("SELECT id FROM society_membership WHERE tenant_id = ? AND id = ?", UUID.class,
                deletion.tenantId(), deletion.membershipId()).isEmpty()) {
            // The backup is older than the membership: there is nothing of this person to erase.
            return Replayed.MEMBERSHIP_NOT_FOUND;
        }
        apply(deletion.tenantId(), deletion.membershipId(), deletion.identityId(), deletion.identityErased());
        int recorded = jdbc.update("INSERT INTO deletion_record (tenant_id, id, request_id, membership_id,"
                + " identity_id, identity_erased, erased_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (tenant_id, membership_id) DO NOTHING", deletion.tenantId(), deletion.id(),
                deletion.requestId(), deletion.membershipId(), deletion.identityId(), deletion.identityErased(),
                Timestamp.from(deletion.erasedAt()));
        if (recorded == 0) {
            return Replayed.ALREADY_RECORDED;
        }
        audit.append(deletion.tenantId(), AuditLog.Action.DATA_DELETED, deletion.id(), "society_membership",
                deletion.membershipId());
        return Replayed.APPLIED;
    }

    /** Every deletion record of every society after {@code afterSeq}, oldest first. */
    @Transactional(readOnly = true)
    public List<DeletionRecord> export(Long afterSeq, int limit) {
        return jdbc.query("SELECT * FROM deletion_record_export(?, ?)", (rs, row) -> new DeletionRecord(
                rs.getLong("seq"), rs.getObject("tenant_id", UUID.class), rs.getObject("id", UUID.class),
                rs.getObject("request_id", UUID.class), rs.getObject("membership_id", UUID.class),
                rs.getObject("identity_id", UUID.class), rs.getBoolean("identity_erased"),
                rs.getTimestamp("erased_at").toInstant()), afterSeq, limit);
    }

    private void apply(UUID tenant, UUID member, UUID identity, boolean eraseIdentity) {
        jdbc.update("UPDATE society_membership SET display_name = ?, email_cipher = NULL, name_verified_at = NULL,"
                + " name_verified_by_firebase_uid = NULL WHERE tenant_id = ? AND id = ?", ERASED_NAME, tenant, member);
        files.expireUploadsOf(tenant, member, PERSONAL_FILES);
        if (eraseIdentity) {
            // The sign-in id becomes a value nobody can sign in with; the phone number is overwritten.
            jdbc.update("UPDATE identity_account SET firebase_uid = 'erased:' || id, phone_number_cipher = ?"
                    + " WHERE id = ? AND firebase_uid NOT LIKE 'erased:%'", new byte[] {0}, identity);
        }
    }

    private UUID identityOf(UUID tenant, UUID member) {
        return jdbc.query("SELECT identity_id FROM society_membership WHERE tenant_id = ? AND id = ?",
                (rs, row) -> rs.getObject(1, UUID.class), tenant, member).getFirst();
    }

    private void finish(UUID tenant, UUID request, String status, String outcome) {
        jdbc.update("UPDATE data_rights_request SET status = ?, outcome = ?, version = version + 1"
                + " WHERE tenant_id = ? AND id = ?", status, outcome, tenant, request);
    }
}
