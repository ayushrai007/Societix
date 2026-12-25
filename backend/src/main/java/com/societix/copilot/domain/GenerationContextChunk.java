package com.societix.copilot.domain;

import java.util.Objects;

/** One retrieved passage sent to the model as grounding, with its kind and source id for citations. */
public record GenerationContextChunk(ModelContextKind kind, String sourceId, String text) {

    public GenerationContextChunk {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(text, "text");
    }

    /** Leaves the passage text out, so a logged chunk never carries tenant data. */
    @Override
    public String toString() {
        return "GenerationContextChunk[kind=" + kind + ", sourceId=" + sourceId + ", text=<" + text.length()
                + " chars>]";
    }
}
