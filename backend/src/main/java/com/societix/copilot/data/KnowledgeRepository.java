package com.societix.copilot.data;

import com.societix.copilot.domain.KnowledgeHit;
import com.societix.copilot.domain.KnowledgeSourceKind;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Knowledge sources and chunks (V50). Every statement runs as the runtime role under RLS: society rows
 * of the transaction's society and HELP rows are visible, and HELP chunks are written only through the
 * {@code knowledge_store_help_chunk} function.
 */
@Repository
public class KnowledgeRepository {

    private final JdbcTemplate jdbcTemplate;

    public KnowledgeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** A current source that still needs chunks for its present text. */
    public record PendingSource(UUID id, String body, String bodySha256) {}

    /** A current source of one society, by kind and owning record. */
    public record CurrentSource(UUID id, int version) {}

    /** Current HELP sources with no chunks for their present text. */
    public List<PendingSource> helpSourcesToIndex() {
        return jdbcTemplate.query(
                """
                SELECT s.id, s.body, s.body_sha256 FROM knowledge_source s
                WHERE s.tenant_id IS NULL AND s.source_kind = 'HELP'
                  AND s.deleted_at IS NULL AND s.superseded_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM knowledge_chunk c
                                  WHERE c.source_id = s.id AND c.source_sha256 = s.body_sha256)
                ORDER BY s.id
                """,
                (row, number) -> new PendingSource(
                        row.getObject("id", UUID.class), row.getString("body"), row.getString("body_sha256")));
    }

    public void storeHelpChunk(UUID sourceId, String sourceSha256, int ordinal, String content, float[] embedding) {
        jdbcTemplate.queryForObject(
                "SELECT knowledge_store_help_chunk(?, ?, ?, ?, ?::vector)::text",
                String.class,
                sourceId,
                sourceSha256,
                ordinal,
                content,
                literal(embedding));
    }

    /** Removes HELP chunks of superseded, deleted or edited HELP sources; returns how many. */
    public int pruneHelpChunks() {
        Integer removed = jdbcTemplate.queryForObject("SELECT knowledge_prune_help_chunks()", Integer.class);
        return removed == null ? 0 : removed;
    }

    /** Locks and returns the current source of the transaction's society for this owning record. */
    public Optional<CurrentSource> currentForUpdate(UUID tenantId, KnowledgeSourceKind kind, String sourceRef) {
        return jdbcTemplate.query(
                        """
                        SELECT id, version FROM knowledge_source
                        WHERE tenant_id = ? AND source_kind = ? AND source_ref = ?
                          AND deleted_at IS NULL AND superseded_at IS NULL
                        FOR UPDATE
                        """,
                        (row, number) -> new CurrentSource(row.getObject("id", UUID.class), row.getInt("version")),
                        tenantId,
                        kind.name(),
                        sourceRef)
                .stream()
                .findFirst();
    }

    public int latestVersion(UUID tenantId, KnowledgeSourceKind kind, String sourceRef) {
        Integer version = jdbcTemplate.queryForObject(
                "SELECT coalesce(max(version), 0) FROM knowledge_source WHERE tenant_id = ? AND source_kind = ? AND source_ref = ?",
                Integer.class,
                tenantId,
                kind.name(),
                sourceRef);
        return version == null ? 0 : version;
    }

    /** Inserts a society source and returns its text hash. */
    public String insertSource(
            UUID id,
            UUID tenantId,
            KnowledgeSourceKind kind,
            String sourceRef,
            String title,
            String body,
            int version,
            LocalDate effectiveFrom) {
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO knowledge_source(id, tenant_id, source_kind, source_ref, title, body, version, effective_from)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING body_sha256
                """,
                String.class,
                id,
                tenantId,
                kind.name(),
                sourceRef,
                title,
                body,
                version,
                Date.valueOf(effectiveFrom));
    }

    public void insertChunk(
            UUID tenantId, UUID sourceId, String sourceSha256, int ordinal, String content, float[] embedding) {
        jdbcTemplate.update(
                """
                INSERT INTO knowledge_chunk(tenant_id, source_id, source_sha256, ordinal, content, embedding)
                VALUES (?, ?, ?, ?, ?, ?::vector)
                """,
                tenantId,
                sourceId,
                sourceSha256,
                ordinal,
                content,
                literal(embedding));
    }

    /** Marks a current society source superseded; returns whether one was changed. */
    public boolean markSuperseded(UUID tenantId, UUID sourceId) {
        return jdbcTemplate.update(
                        """
                        UPDATE knowledge_source SET superseded_at = now()
                        WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL AND superseded_at IS NULL
                        """,
                        tenantId,
                        sourceId)
                == 1;
    }

    /** Marks a society source deleted and clears its text; returns whether one was changed. */
    public boolean markDeleted(UUID tenantId, UUID sourceId) {
        return jdbcTemplate.update(
                        "UPDATE knowledge_source SET deleted_at = now(), body = '' WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        tenantId,
                        sourceId)
                == 1;
    }

    public int deleteChunks(UUID tenantId, UUID sourceId) {
        return jdbcTemplate.update("DELETE FROM knowledge_chunk WHERE tenant_id = ? AND source_id = ?", tenantId, sourceId);
    }

    /**
     * The chunks nearest to {@code query} by cosine distance among those RLS shows (the transaction's
     * society and HELP) whose source kind is one of {@code kinds}, skipping deleted, superseded and stale
     * ones. The kind filter runs before the ordering and limit, so the limit fills from allowed kinds.
     */
    public List<KnowledgeHit> search(float[] query, Collection<KnowledgeSourceKind> kinds, int limit) {
        if (kinds.isEmpty()) {
            return List.of();
        }
        String kindArray = kinds.stream().map(Enum::name).collect(Collectors.joining(",", "{", "}"));
        // Keep scanning the HNSW index until enough rows pass the filters (pgvector 0.8).
        jdbcTemplate.queryForObject("SELECT set_config('hnsw.iterative_scan', 'strict_order', true)", String.class);
        String vector = literal(query);
        return jdbcTemplate.query(
                """
                SELECT c.id, c.ordinal, s.source_kind, s.id AS source_id, s.source_ref, s.title, s.version, s.effective_from,
                       c.content, 1 - (c.embedding <=> ?::vector) AS score
                FROM knowledge_chunk c
                JOIN knowledge_source s ON s.id = c.source_id
                WHERE s.deleted_at IS NULL AND s.superseded_at IS NULL AND c.source_sha256 = s.body_sha256
                  AND s.tenant_id IS NOT DISTINCT FROM c.tenant_id
                  AND s.source_kind = ANY (?::text[])
                ORDER BY c.embedding <=> ?::vector
                LIMIT ?
                """,
                (row, number) -> new KnowledgeHit(
                        row.getLong("id"),
                        row.getInt("ordinal"),
                        KnowledgeSourceKind.valueOf(row.getString("source_kind")),
                        row.getObject("source_id", UUID.class),
                        row.getString("source_ref"),
                        row.getString("title"),
                        row.getInt("version"),
                        row.getObject("effective_from", LocalDate.class),
                        row.getString("content"),
                        row.getDouble("score")),
                vector,
                kindArray,
                vector,
                limit);
    }

    static String literal(float[] embedding) {
        StringBuilder text = new StringBuilder(embedding.length * 12).append('[');
        for (int index = 0; index < embedding.length; index++) {
            if (index > 0) {
                text.append(',');
            }
            text.append(embedding[index]);
        }
        return text.append(']').toString();
    }
}
