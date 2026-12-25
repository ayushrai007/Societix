package com.societix.copilot.internal;

import com.societix.copilot.data.KnowledgeRepository;
import com.societix.copilot.data.KnowledgeRepository.CurrentSource;
import com.societix.copilot.domain.KnowledgeChunker;
import com.societix.copilot.domain.KnowledgeEmbedder;
import com.societix.copilot.domain.KnowledgeHit;
import com.societix.copilot.domain.KnowledgeSourceKind;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The knowledge index (SOC-180): stores society sources with their chunks and embeddings, removes them
 * on deletion or supersession in the same transaction, and searches a society's chunks together with
 * the shared HELP corpus. HELP sources are indexed by {@link KnowledgeHelpIndexer}.
 */
@Service
public class KnowledgeIndexService {

    public static final int MAX_QUERY_LENGTH = 500;
    public static final int MIN_QUERY_LENGTH = 2;
    public static final int MAX_LIMIT = 20;

    private final TenantSql tenantSql;
    private final KnowledgeRepository knowledge;
    private final KnowledgeEmbedder embedder;

    public KnowledgeIndexService(TenantSql tenantSql, KnowledgeRepository knowledge, KnowledgeEmbedder embedder) {
        this.tenantSql = tenantSql;
        this.knowledge = knowledge;
        this.embedder = embedder;
    }

    /**
     * Stores a new version of a society source and its chunks. A current version of the same record is
     * superseded and its chunks removed in the same transaction.
     *
     * @return the new source's id
     */
    @Transactional
    public UUID indexSocietySource(
            UUID societyId,
            KnowledgeSourceKind kind,
            String sourceRef,
            String title,
            String body,
            LocalDate effectiveFrom) {
        if (!kind.societyOwned()) {
            throw invalid("HELP articles are written only by platform migrations");
        }
        if (!kind.indexed()) {
            throw invalid(kind + " sources wait on their owning store and are not indexed yet");
        }
        if (body == null || body.isBlank() || title == null || title.isBlank() || sourceRef == null
                || sourceRef.isBlank() || effectiveFrom == null) {
            throw invalid("A knowledge source needs a reference, a title, text and an effective date");
        }
        tenantSql.setTenant(societyId);
        Optional<CurrentSource> current = knowledge.currentForUpdate(societyId, kind, sourceRef);
        current.ifPresent(source -> {
            knowledge.markSuperseded(societyId, source.id());
            knowledge.deleteChunks(societyId, source.id());
        });
        UUID id = UUID.randomUUID();
        int version = knowledge.latestVersion(societyId, kind, sourceRef) + 1;
        String sha256 = knowledge.insertSource(id, societyId, kind, sourceRef, title.strip(), body, version, effectiveFrom);
        List<String> chunks = KnowledgeChunker.chunks(body);
        for (int ordinal = 0; ordinal < chunks.size(); ordinal++) {
            float[] embedding = embedder.embed(chunks.get(ordinal));
            if (isZero(embedding)) {
                continue;
            }
            knowledge.insertChunk(societyId, id, sha256, ordinal, chunks.get(ordinal), embedding);
        }
        return id;
    }

    /** Marks a society source superseded and removes its chunks; returns whether it was current. */
    @Transactional
    public boolean supersedeSocietySource(UUID societyId, UUID sourceId) {
        tenantSql.setTenant(societyId);
        boolean changed = knowledge.markSuperseded(societyId, sourceId);
        knowledge.deleteChunks(societyId, sourceId);
        return changed;
    }

    /**
     * Deletes a society source: clears its text and removes its chunks in one transaction. Deletions and
     * DPDP erasures (SOC-143) call this.
     */
    @Transactional
    public boolean deleteSocietySource(UUID societyId, UUID sourceId) {
        tenantSql.setTenant(societyId);
        boolean changed = knowledge.markDeleted(societyId, sourceId);
        knowledge.deleteChunks(societyId, sourceId);
        return changed;
    }

    /**
     * The chunks most similar to {@code query}, from the society's sources and the HELP corpus, limited
     * to the source kinds that {@code roles} may read ({@link KnowledgeSourceKind#readableBy}).
     */
    @Transactional(readOnly = true)
    public List<KnowledgeHit> search(UUID societyId, Collection<Role> roles, String query, int limit) {
        String text = query == null ? "" : query.strip();
        if (text.length() < MIN_QUERY_LENGTH || text.length() > MAX_QUERY_LENGTH) {
            throw invalid("q must be between " + MIN_QUERY_LENGTH + " and " + MAX_QUERY_LENGTH + " characters");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw invalid("limit must be between 1 and " + MAX_LIMIT);
        }
        List<KnowledgeSourceKind> kinds = KnowledgeSourceKind.readableBy(roles);
        if (kinds.isEmpty()) {
            return List.of();
        }
        tenantSql.setTenant(societyId);
        float[] embedding = embedder.embed(text);
        if (isZero(embedding)) {
            return List.of();
        }
        return knowledge.search(embedding, kinds, limit);
    }

    static boolean isZero(float[] embedding) {
        for (float value : embedding) {
            if (value != 0f) {
                return false;
            }
        }
        return true;
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Invalid knowledge request", detail, "KNOWLEDGE");
    }
}
