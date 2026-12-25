package com.societix.copilot.domain;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A local, deterministic embedder: feature hashing of normalised words and word pairs into
 * {@link #DIMENSION} signed buckets, then L2 normalisation. It needs no network or API key, so tests and
 * local development index and search without a provider. It matches words, not meaning; the product
 * owner picks the real provider later (see docs/api/knowledge-index.md).
 */
public final class HashingKnowledgeEmbedder implements KnowledgeEmbedder {

    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "does", "for", "from", "how", "i", "if",
            "in", "into", "is", "it", "its", "me", "my", "of", "on", "or", "our", "so", "such", "that", "the",
            "their", "then", "there", "they", "this", "to", "was", "we", "what", "when", "where", "which", "who",
            "why", "will", "with", "you", "your");
    private static final double PAIR_WEIGHT = 0.5;

    @Override
    public String model() {
        return "societix-hashing-v1";
    }

    @Override
    public float[] embed(String text) {
        List<String> words = words(text);
        Map<String, Double> features = new LinkedHashMap<>();
        for (int index = 0; index < words.size(); index++) {
            features.merge(words.get(index), 1.0, Double::sum);
            if (index + 1 < words.size()) {
                features.merge(words.get(index) + ' ' + words.get(index + 1), PAIR_WEIGHT, Double::sum);
            }
        }
        double[] sums = new double[DIMENSION];
        features.forEach((feature, count) -> {
            long hash = fnv1a(feature);
            int bucket = (int) Long.remainderUnsigned(hash, DIMENSION);
            double sign = (hash >>> 63) == 0 ? 1.0 : -1.0;
            // Sub-linear term frequency, so a repeated word does not drown the others.
            double weight = count >= 1.0 ? 1.0 + Math.log(count) : count;
            sums[bucket] += sign * weight;
        });
        double norm = 0;
        for (double sum : sums) {
            norm += sum * sum;
        }
        float[] vector = new float[DIMENSION];
        if (norm == 0) {
            return vector;
        }
        double length = Math.sqrt(norm);
        for (int index = 0; index < DIMENSION; index++) {
            vector[index] = (float) (sums[index] / length);
        }
        return vector;
    }

    /** Lower-cased, accent-folded words without stop words, with a plural {@code s} removed. */
    static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        if (text == null) {
            return words;
        }
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
        for (String word : NON_WORD.split(folded)) {
            if (word.isEmpty() || STOP_WORDS.contains(word)) {
                continue;
            }
            words.add(stem(word));
        }
        return words;
    }

    private static String stem(String word) {
        if (word.length() > 4 && word.endsWith("ies")) {
            return word.substring(0, word.length() - 3) + 'y';
        }
        if (word.length() > 3 && word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us")) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }

    private static long fnv1a(String feature) {
        long hash = 0xcbf29ce484222325L;
        for (byte value : feature.getBytes(StandardCharsets.UTF_8)) {
            hash ^= value & 0xff;
            hash *= 0x100000001b3L;
        }
        // Final avalanche so nearby inputs spread over buckets and signs.
        hash ^= hash >>> 33;
        hash *= 0xff51afd7ed558ccdL;
        hash ^= hash >>> 33;
        return hash;
    }
}
