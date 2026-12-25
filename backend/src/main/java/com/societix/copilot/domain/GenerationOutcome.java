package com.societix.copilot.domain;

/** What a {@link TextGenerator} call ends with: text, or a typed failure. */
public sealed interface GenerationOutcome permits GenerationResult, GenerationFailure {}
