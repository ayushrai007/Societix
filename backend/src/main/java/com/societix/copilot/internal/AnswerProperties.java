package com.societix.copilot.internal;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code societix.copilot.qa.*}: the copilot answer endpoint (SOC-181, docs/api/copilot-answers.md).
 * The prefix is {@code qa}, not {@code answers}, so the {@code SOCIETIX_COPILOT_ANSWERS_*} variables of
 * the model use case cannot bind here through relaxed binding. Which context kinds may reach the model
 * is not set here: it is the data-residency guard {@code societix.copilot.models.allowed-context-kinds}
 * ({@code HELP} only by default).
 *
 * @param deadline the most time one answer may take, measured in the server from the moment the
 *     request reaches the answer service to the moment its response is built; retrieval, the safe
 *     query and the model share it
 * @param responseReserve time kept back from the model for building the response and recording it
 * @param minModelTime the least time left for the model to be worth calling; with less, the answer
 *     falls back at once
 * @param retrievalLimit how many knowledge chunks are retrieved and may be sent to the model
 * @param minScore the least cosine similarity a retrieved chunk needs to be used at all; search always
 *     returns its nearest chunks, however far, so this keeps unrelated ones out. 0.1 suits the local
 *     hashing embedder, where unrelated text scores below about 0.07; a real embedder needs its own value
 * @param requestsPerUserPerMinute questions one person may ask per minute, counted in Redis
 */
@ConfigurationProperties("societix.copilot.qa")
record AnswerProperties(
        @DefaultValue("PT2.5S") Duration deadline,
        @DefaultValue("PT0.1S") Duration responseReserve,
        @DefaultValue("PT0.2S") Duration minModelTime,
        @DefaultValue("4") int retrievalLimit,
        @DefaultValue("0.1") double minScore,
        @DefaultValue("20") int requestsPerUserPerMinute) {

    AnswerProperties {
        if (deadline == null || deadline.isNegative() || deadline.isZero()) {
            throw new IllegalStateException("societix.copilot.qa.deadline must be positive");
        }
        if (responseReserve == null || responseReserve.isNegative() || responseReserve.compareTo(deadline) >= 0) {
            throw new IllegalStateException(
                    "societix.copilot.qa.response-reserve must be zero or more and shorter than the deadline");
        }
        if (minModelTime == null || minModelTime.isNegative()) {
            throw new IllegalStateException("societix.copilot.qa.min-model-time must not be negative");
        }
        if (retrievalLimit < 1 || retrievalLimit > KnowledgeIndexService.MAX_LIMIT) {
            throw new IllegalStateException("societix.copilot.qa.retrieval-limit must be between 1 and "
                    + KnowledgeIndexService.MAX_LIMIT);
        }
        if (minScore < -1 || minScore > 1) {
            throw new IllegalStateException("societix.copilot.qa.min-score must be between -1 and 1");
        }
        if (requestsPerUserPerMinute < 1) {
            throw new IllegalStateException("societix.copilot.qa.requests-per-user-per-minute must be positive");
        }
    }
}
