package com.societix.copilot.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class HashingKnowledgeEmbedderTest {

    private final HashingKnowledgeEmbedder embedder = new HashingKnowledgeEmbedder();

    @Test
    void embeddingsAreUnitLengthDeterministicAndOfTheColumnSize() {
        float[] first = embedder.embed("How do I approve a new member?");
        assertThat(embedder.dimension()).isEqualTo(1024);
        assertThat(first).hasSize(1024);
        assertThat(norm(first)).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-5));
        assertThat(embedder.embed("How do I approve a new member?")).isEqualTo(first);
        assertThat(norm(embedder.embed("how do I"))).isZero();
    }

    @Test
    void relatedTextIsCloserThanUnrelatedText() {
        float[] query = embedder.embed("approving members");
        double related = dot(query, embedder.embed("Approve the member request in the queue"));
        double unrelated = dot(query, embedder.embed("The trial balance lists debits and credits"));
        assertThat(related).isGreaterThan(unrelated);
    }

    @Test
    void chunksAreVerbatimPartsOfTheSourceWithinTheLimit() {
        String text = "First sentence here. ".repeat(80) + "\nLast line without a full stop";
        List<String> chunks = KnowledgeChunker.chunks(text);
        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(text).contains(chunk);
            assertThat(chunk.length()).isLessThanOrEqualTo(KnowledgeChunker.MAX_CHUNK_LENGTH);
        });
        assertThat(chunks.getLast()).endsWith("Last line without a full stop");
        assertThat(KnowledgeChunker.chunks("   ")).isEmpty();
    }

    private static double norm(float[] vector) {
        return Math.sqrt(dot(vector, vector));
    }

    private static double dot(float[] left, float[] right) {
        double sum = 0;
        for (int index = 0; index < left.length; index++) {
            sum += left[index] * right[index];
        }
        return sum;
    }
}
