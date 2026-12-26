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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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

    /**
     * Embeddings that may run at once for {@link #search(UUID, Collection, String, int, Deadline)}, counting
     * any still running after their caller stopped waiting, so a stuck embedder cannot pile up threads.
     */
    static final int MAX_EMBEDDINGS_IN_FLIGHT = 32;

    private static final ThreadFactory EMBEDDING_THREADS =
            Thread.ofVirtual().name("copilot-embedding-", 0).factory();

    private final TenantSql tenantSql;
    private final KnowledgeRepository knowledge;
    private final KnowledgeEmbedder embedder;
    private final StatementTimeout statementTimeout;
    private final TransactionTemplate reads;
    private final Semaphore embeddingsInFlight = new Semaphore(MAX_EMBEDDINGS_IN_FLIGHT);

    KnowledgeIndexService(TenantSql tenantSql, KnowledgeRepository knowledge, KnowledgeEmbedder embedder,
                          StatementTimeout statementTimeout, PlatformTransactionManager transactions) {
        this.tenantSql = tenantSql;
        this.knowledge = knowledge;
        this.embedder = embedder;
        this.statementTimeout = statementTimeout;
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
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

    /**
     * {@link #search(UUID, Collection, String, int)}, finished by {@code deadline} or cut off: the embedding
     * runs on its own virtual thread and is waited for only until the deadline, and the database search
     * runs with {@code statement_timeout} set to what is left (see {@link StatementTimeout}). The embedding
     * is made before the read-only transaction opens, so no connection is held while it runs.
     *
     * @throws org.springframework.dao.QueryTimeoutException when the deadline passes first (the server's
     *     cancellation of the statement may instead arrive as another {@code DataAccessException} for which
     *     {@link StatementTimeout#isTimeout} is true)
     */
    public List<KnowledgeHit> search(UUID societyId, Collection<Role> roles, String query, int limit,
                                     Deadline deadline) {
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
        float[] embedding = embed(text, deadline);
        if (isZero(embedding)) {
            return List.of();
        }
        return reads.execute(status -> {
            tenantSql.setTenant(societyId);
            statementTimeout.limit(deadline);
            return knowledge.search(embedding, kinds, limit);
        });
    }

    /** The embedding of {@code text}, waited for no later than {@code deadline}. */
    private float[] embed(String text, Deadline deadline) {
        if (deadline.leavesLessThan(StatementTimeout.MIN_STAGE_TIME)) {
            throw StatementTimeout.expired();
        }
        try {
            if (!embeddingsInFlight.tryAcquire(deadline.remaining().toNanos(), TimeUnit.NANOSECONDS)) {
                throw StatementTimeout.expired();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw StatementTimeout.expired();
        }
        CompletableFuture<float[]> result = new CompletableFuture<>();
        // A plain thread, not an executor task: it always runs, so its permit is always given back.
        Thread worker = EMBEDDING_THREADS.newThread(() -> {
            try {
                result.complete(embedder.embed(text));
            } catch (Throwable failed) {
                result.completeExceptionally(failed);
            } finally {
                embeddingsInFlight.release();
            }
        });
        worker.start();
        try {
            return result.get(deadline.remaining().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            worker.interrupt();
            throw StatementTimeout.expired();
        } catch (InterruptedException interrupted) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw StatementTimeout.expired();
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failed.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("The embedder failed", failed.getCause());
        }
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
