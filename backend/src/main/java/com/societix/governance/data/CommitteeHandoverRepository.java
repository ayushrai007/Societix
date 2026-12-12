package com.societix.governance.data;

import com.societix.governance.domain.CommitteeHandover;
import com.societix.governance.domain.HandoverPack;
import com.societix.governance.domain.HandoverStatus;
import com.societix.platform.identity.domain.Role;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Committee handovers with their signatory plans, packs, access changes and acknowledgements. */
@Repository
public class CommitteeHandoverRepository {

    private static final String SELECT = """
            SELECT id, outgoing_term_id, incoming_term_id, status, created_by_membership_id, created_at,
                   transferred_by_membership_id, transferred_at, transferred_pack_version,
                   cancelled_by_membership_id, cancelled_at
            FROM committee_handover
            """;

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public CommitteeHandoverRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    /** Inserts a DRAFT handover; returns false if the society already has one in DRAFT. */
    public boolean insert(UUID tenantId, CommitteeHandover handover) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO committee_handover(
                    id, tenant_id, outgoing_term_id, incoming_term_id, created_by_membership_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """,
                handover.id(),
                tenantId,
                handover.outgoingTermId(),
                handover.incomingTermId(),
                handover.createdByMembershipId(),
                Timestamp.from(handover.createdAt()));
        if (inserted != 1) {
            return false;
        }
        for (CommitteeHandover.SignatoryPlan plan : handover.signatoryPlan()) {
            for (UUID membershipId : plan.signatoryMembershipIds()) {
                jdbcTemplate.update(
                        """
                        INSERT INTO committee_handover_signatory_plan(tenant_id, handover_id, bank_account_id, membership_id)
                        VALUES (?, ?, ?, ?)
                        """,
                        tenantId,
                        handover.id(),
                        plan.bankAccountId(),
                        membershipId);
            }
        }
        return true;
    }

    public Optional<CommitteeHandover> find(UUID handoverId) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", this::map, handoverId).stream()
                .findFirst()
                .map(this::withDetails);
    }

    public Optional<CommitteeHandover> findForUpdate(UUID handoverId) {
        return jdbcTemplate.query(SELECT + " WHERE id = ? FOR UPDATE", this::map, handoverId).stream()
                .findFirst()
                .map(this::withDetails);
    }

    public boolean draftExists() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM committee_handover WHERE status = 'DRAFT'", Integer.class);
        return count != null && count > 0;
    }

    /** One page, newest first; fetches one extra row so the caller can tell if more exist. */
    public List<CommitteeHandover> page(int page, int size) {
        return jdbcTemplate.query(SELECT + " ORDER BY created_at DESC, id LIMIT ? OFFSET ?", this::map, size + 1, (long) page * size)
                .stream()
                .map(this::withDetails)
                .toList();
    }

    public int markTransferred(UUID handoverId, UUID membershipId, Instant at, int packVersion) {
        return jdbcTemplate.update(
                """
                UPDATE committee_handover
                SET status = 'TRANSFERRED', transferred_by_membership_id = ?, transferred_at = ?,
                    transferred_pack_version = ?
                WHERE id = ? AND status = 'DRAFT'
                """,
                membershipId,
                Timestamp.from(at),
                packVersion,
                handoverId);
    }

    public int markCancelled(UUID handoverId, UUID membershipId, Instant at) {
        return jdbcTemplate.update(
                """
                UPDATE committee_handover SET status = 'CANCELLED', cancelled_by_membership_id = ?, cancelled_at = ?
                WHERE id = ? AND status = 'DRAFT'
                """,
                membershipId,
                Timestamp.from(at),
                handoverId);
    }

    public int markAcknowledged(UUID handoverId) {
        return jdbcTemplate.update(
                "UPDATE committee_handover SET status = 'ACKNOWLEDGED' WHERE id = ? AND status = 'TRANSFERRED'", handoverId);
    }

    /**
     * Stores a pack version. The caller holds the handover row lock and passes the next version, so
     * versions are gapless; the unique key rejects a duplicate. The digest is computed by PostgreSQL
     * over the stored {@code jsonb} text, so it can be re-checked from the table alone.
     */
    public HandoverPack insertPack(
            UUID tenantId, UUID handoverId, int next, UUID membershipId, Instant at, JsonNode content) {
        UUID packId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO committee_handover_pack(
                    id, tenant_id, handover_id, version, generated_by_membership_id, generated_at, content, content_sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, encode(sha256(convert_to((?::jsonb)::text, 'UTF8')), 'hex'))
                """,
                packId,
                tenantId,
                handoverId,
                next,
                membershipId,
                Timestamp.from(at),
                write(content),
                write(content));
        return pack(handoverId, next).orElseThrow();
    }

    public Optional<HandoverPack> pack(UUID handoverId, int version) {
        return jdbcTemplate.query(PACK_SELECT + " WHERE handover_id = ? AND version = ?", this::mapPack, handoverId, version)
                .stream()
                .findFirst();
    }

    public Optional<HandoverPack> latestPack(UUID handoverId) {
        return jdbcTemplate.query(PACK_SELECT + " WHERE handover_id = ? ORDER BY version DESC LIMIT 1", this::mapPack, handoverId)
                .stream()
                .findFirst();
    }

    /** Pack versions without their content, newest first. */
    public List<HandoverPack> packVersions(UUID handoverId) {
        return jdbcTemplate.query(
                """
                SELECT id, handover_id, version, generated_by_membership_id, generated_at, content_sha256, NULL AS content
                FROM committee_handover_pack WHERE handover_id = ? ORDER BY version DESC
                """,
                this::mapPack,
                handoverId);
    }

    public void insertAccessChange(UUID tenantId, UUID handoverId, CommitteeHandover.AccessChange change) {
        jdbcTemplate.update(
                """
                INSERT INTO committee_access_change(tenant_id, handover_id, membership_id, roles_before, roles_after, changed_at)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?)
                """,
                tenantId,
                handoverId,
                change.membershipId(),
                writeRoles(change.rolesBefore()),
                writeRoles(change.rolesAfter()),
                Timestamp.from(change.changedAt()));
    }

    /** Records an acknowledgement; returns false if this member already acknowledged the handover. */
    public boolean insertAcknowledgement(UUID tenantId, UUID handoverId, CommitteeHandover.Acknowledgement acknowledgement) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO committee_handover_acknowledgement(
                            tenant_id, handover_id, membership_id, pack_version, acknowledged_at)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """,
                        tenantId,
                        handoverId,
                        acknowledgement.membershipId(),
                        acknowledgement.packVersion(),
                        Timestamp.from(acknowledgement.acknowledgedAt()))
                == 1;
    }

    private static final String PACK_SELECT = """
            SELECT id, handover_id, version, generated_by_membership_id, generated_at, content_sha256, content::text AS content
            FROM committee_handover_pack
            """;

    private CommitteeHandover withDetails(CommitteeHandover handover) {
        Map<UUID, Set<UUID>> plan = new LinkedHashMap<>();
        jdbcTemplate.query(
                """
                SELECT bank_account_id, membership_id FROM committee_handover_signatory_plan
                WHERE handover_id = ? ORDER BY bank_account_id, membership_id
                """,
                rs -> {
                    plan.computeIfAbsent(rs.getObject("bank_account_id", UUID.class), key -> new LinkedHashSet<>())
                            .add(rs.getObject("membership_id", UUID.class));
                },
                handover.id());
        List<CommitteeHandover.AccessChange> changes = jdbcTemplate.query(
                """
                SELECT membership_id, roles_before::text AS roles_before, roles_after::text AS roles_after, changed_at
                FROM committee_access_change WHERE handover_id = ? ORDER BY id
                """,
                (rs, rowNumber) -> new CommitteeHandover.AccessChange(
                        rs.getObject("membership_id", UUID.class),
                        readRoles(rs.getString("roles_before")),
                        readRoles(rs.getString("roles_after")),
                        rs.getTimestamp("changed_at").toInstant()),
                handover.id());
        List<CommitteeHandover.Acknowledgement> acknowledgements = jdbcTemplate.query(
                """
                SELECT membership_id, pack_version, acknowledged_at FROM committee_handover_acknowledgement
                WHERE handover_id = ? ORDER BY acknowledged_at, membership_id
                """,
                (rs, rowNumber) -> new CommitteeHandover.Acknowledgement(
                        rs.getObject("membership_id", UUID.class),
                        rs.getInt("pack_version"),
                        rs.getTimestamp("acknowledged_at").toInstant()),
                handover.id());
        return new CommitteeHandover(
                handover.id(),
                handover.outgoingTermId(),
                handover.incomingTermId(),
                handover.status(),
                handover.createdByMembershipId(),
                handover.createdAt(),
                handover.transferredByMembershipId(),
                handover.transferredAt(),
                handover.transferredPackVersion(),
                handover.cancelledByMembershipId(),
                handover.cancelledAt(),
                plan.entrySet().stream()
                        .map(entry -> new CommitteeHandover.SignatoryPlan(entry.getKey(), entry.getValue()))
                        .toList(),
                changes,
                acknowledgements);
    }

    private CommitteeHandover map(ResultSet rs, int rowNumber) throws SQLException {
        return new CommitteeHandover(
                rs.getObject("id", UUID.class),
                rs.getObject("outgoing_term_id", UUID.class),
                rs.getObject("incoming_term_id", UUID.class),
                HandoverStatus.valueOf(rs.getString("status")),
                rs.getObject("created_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getObject("transferred_by_membership_id", UUID.class),
                instant(rs, "transferred_at"),
                rs.getObject("transferred_pack_version", Integer.class),
                rs.getObject("cancelled_by_membership_id", UUID.class),
                instant(rs, "cancelled_at"),
                List.of(),
                List.of(),
                List.of());
    }

    private HandoverPack mapPack(ResultSet rs, int rowNumber) throws SQLException {
        String content = rs.getString("content");
        return new HandoverPack(
                rs.getObject("id", UUID.class),
                rs.getObject("handover_id", UUID.class),
                rs.getInt("version"),
                rs.getObject("generated_by_membership_id", UUID.class),
                rs.getTimestamp("generated_at").toInstant(),
                rs.getString("content_sha256"),
                content == null ? null : read(content));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Set<Role> readRoles(String json) {
        Set<Role> roles = new LinkedHashSet<>();
        read(json).forEach(value -> Role.fromClaim(value.asString()).ifPresent(roles::add));
        return roles;
    }

    private String writeRoles(Set<Role> roles) {
        return write(jsonMapper.valueToTree(roles.stream().map(Role::name).sorted().toList()));
    }

    private JsonNode read(String json) {
        try {
            return jsonMapper.readTree(json);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Stored handover JSON is invalid", exception);
        }
    }

    private String write(JsonNode node) {
        try {
            return jsonMapper.writeValueAsString(node);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Could not serialize handover JSON", exception);
        }
    }
}
