package com.societix.copilot.internal;

import com.societix.copilot.data.KnowledgeRepository;
import com.societix.copilot.data.KnowledgeRepository.PendingSource;
import com.societix.copilot.domain.KnowledgeChunker;
import com.societix.copilot.domain.KnowledgeEmbedder;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Indexes the HELP corpus when the application starts. HELP sources are written by platform migrations
 * with no embeddings; this computes their chunks and embeddings and stores them through
 * {@code knowledge_store_help_chunk}, the one database path allowed to write NULL-tenant chunks. It
 * first removes chunks of superseded, deleted or edited HELP sources. Each source is indexed in its own
 * transaction, and running it twice (or on two instances) is harmless.
 */
@Component
class KnowledgeHelpIndexer {

    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeHelpIndexer.class);

    private final KnowledgeRepository knowledge;
    private final KnowledgeEmbedder embedder;
    private final TransactionTemplate transactions;

    KnowledgeHelpIndexer(
            KnowledgeRepository knowledge, KnowledgeEmbedder embedder, PlatformTransactionManager transactionManager) {
        this.knowledge = knowledge;
        this.embedder = embedder;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @EventListener(ApplicationReadyEvent.class)
    void indexOnStartup() {
        try {
            int indexed = indexHelp();
            if (indexed > 0) {
                LOG.info("Indexed {} HELP knowledge sources with {}", indexed, embedder.model());
            }
        } catch (RuntimeException exception) {
            // Search keeps working on whatever is indexed; the next start retries.
            LOG.warn("HELP knowledge indexing failed", exception);
        }
    }

    /** Prunes stale HELP chunks and indexes every current HELP source that has none; returns how many. */
    int indexHelp() {
        transactions.executeWithoutResult(status -> knowledge.pruneHelpChunks());
        List<PendingSource> pending = transactions.execute(status -> knowledge.helpSourcesToIndex());
        if (pending == null) {
            return 0;
        }
        for (PendingSource source : pending) {
            transactions.executeWithoutResult(status -> {
                List<String> chunks = KnowledgeChunker.chunks(source.body());
                for (int ordinal = 0; ordinal < chunks.size(); ordinal++) {
                    float[] embedding = embedder.embed(chunks.get(ordinal));
                    if (!KnowledgeIndexService.isZero(embedding)) {
                        knowledge.storeHelpChunk(source.id(), source.bodySha256(), ordinal, chunks.get(ordinal), embedding);
                    }
                }
            });
        }
        return pending.size();
    }
}
