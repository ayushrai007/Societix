package com.societix.copilot.domain;

/**
 * Turns text into an embedding for the knowledge index. Every implementation returns unit-length
 * vectors of {@link #dimension()} floats, the size of {@code knowledge_chunk.embedding}.
 *
 * <p>Switching provider means a new implementation and a re-index of every chunk, because vectors from
 * two models cannot be compared; a provider with a different size also needs a new migration.
 */
public interface KnowledgeEmbedder {

    /** The size of {@code knowledge_chunk.embedding} set by V50. */
    int DIMENSION = 1024;

    /** The number of floats in every embedding; always {@link #DIMENSION}. */
    default int dimension() {
        return DIMENSION;
    }

    /** A name for the model, kept for logs and re-index decisions. */
    String model();

    /** The embedding of {@code text}: unit length, or all zeros when the text holds no searchable word. */
    float[] embed(String text);
}
