package com.societix.copilot.api;

import com.societix.copilot.domain.KnowledgeHit;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** The chunks found by a knowledge search, most similar first. */
public record KnowledgeSearchResponse(List<Item> items) {

    /** One chunk: where it comes from, which version, its text and its cosine similarity. */
    public record Item(
            String sourceKind,
            UUID sourceId,
            String sourceRef,
            String title,
            int version,
            LocalDate effectiveFrom,
            String excerpt,
            double score) {}

    static KnowledgeSearchResponse of(List<KnowledgeHit> hits) {
        return new KnowledgeSearchResponse(hits.stream()
                .map(hit -> new Item(
                        hit.sourceKind().name(),
                        hit.sourceId(),
                        hit.sourceRef(),
                        hit.title(),
                        hit.version(),
                        hit.effectiveFrom(),
                        hit.excerpt(),
                        Math.round(hit.score() * 10000) / 10000.0))
                .toList());
    }
}
