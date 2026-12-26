package com.societix.copilot.domain;

import java.time.LocalDate;
import java.util.UUID;

/** One chunk found by a knowledge search, with its cosine similarity to the query (1 is identical). */
public record KnowledgeHit(
        long chunkId,
        KnowledgeSourceKind sourceKind,
        UUID sourceId,
        String sourceRef,
        String title,
        int version,
        LocalDate effectiveFrom,
        String excerpt,
        double score) {}
