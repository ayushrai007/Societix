package com.societix.copilot.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts source text into chunks of whole sentences, each at most {@link #MAX_CHUNK_LENGTH} characters
 * where the sentences allow. Every chunk is a verbatim part of the source, which the HELP write path in
 * V50 checks.
 */
public final class KnowledgeChunker {

    public static final int MAX_CHUNK_LENGTH = 600;
    /** The database limit on {@code knowledge_chunk.content}. */
    static final int HARD_LIMIT = 4000;

    private KnowledgeChunker() {}

    public static List<String> chunks(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }
        List<int[]> sentences = sentences(text);
        int start = -1;
        int end = -1;
        for (int[] sentence : sentences) {
            if (start >= 0 && sentence[1] - start > MAX_CHUNK_LENGTH) {
                add(chunks, text, start, end);
                start = -1;
            }
            if (start < 0) {
                start = sentence[0];
            }
            end = sentence[1];
        }
        if (start >= 0) {
            add(chunks, text, start, end);
        }
        return chunks;
    }

    private static void add(List<String> chunks, String text, int start, int end) {
        for (int from = start; from < end; from += HARD_LIMIT) {
            String chunk = text.substring(from, Math.min(end, from + HARD_LIMIT)).strip();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
        }
    }

    /** Sentence spans [start, end) split after '.', '!', '?' or a newline. */
    private static List<int[]> sentences(String text) {
        List<int[]> spans = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            boolean boundary = current == '\n'
                    || ((current == '.' || current == '!' || current == '?')
                            && (index + 1 == text.length() || Character.isWhitespace(text.charAt(index + 1))));
            if (boundary) {
                spans.add(new int[] {start, index + 1});
                start = index + 1;
            }
        }
        if (start < text.length()) {
            spans.add(new int[] {start, text.length()});
        }
        return spans.stream().filter(span -> !text.substring(span[0], span[1]).isBlank()).toList();
    }
}
