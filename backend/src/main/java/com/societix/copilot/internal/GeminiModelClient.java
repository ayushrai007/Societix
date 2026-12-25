package com.societix.copilot.internal;

import com.societix.copilot.domain.GenerationContextChunk;
import com.societix.copilot.domain.GenerationFailure.Reason;
import com.societix.copilot.domain.GenerationRequest;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Google Gemini's {@code generateContent} REST method over plain HTTP, with no vendor SDK. The same
 * request body serves the Gemini API ({@code generativelanguage.googleapis.com}) and Vertex AI's
 * API-key endpoints; the URL comes from configuration.
 *
 * <p>The API key goes in the {@code x-goog-api-key} header, never in the URL. Nothing here logs, and no
 * failure detail carries request or response text.
 */
final class GeminiModelClient implements ModelClient {

    private final HttpClient http;
    private final JsonMapper json;
    private final String apiKey;

    GeminiModelClient(HttpClient http, JsonMapper json, String apiKey) {
        this.http = http;
        this.json = json;
        this.apiKey = apiKey;
    }

    @Override
    public ModelCall call(ModelTarget target, GenerationRequest request, int maxOutputTokens, Duration timeout) {
        HttpRequest httpRequest = HttpRequest.newBuilder(target.generateUri())
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body(target, request, maxOutputTokens)))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException exception) {
            return failed(Reason.TIMEOUT, true, "Gemini did not answer before the attempt timeout");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return failed(Reason.TIMEOUT, false, "Gemini call stopped at the use case deadline");
        } catch (IOException exception) {
            return failed(Reason.UNAVAILABLE, true, "Gemini could not be reached");
        }
        int status = response.statusCode();
        if (status == 200) {
            return parse(response.body());
        }
        if (status == 429) {
            return new ModelCall.Failed(Reason.RATE_LIMITED, true, retryAfter(response),
                    "Gemini answered 429 (rate limited or out of quota)");
        }
        if (status == 408) {
            return failed(Reason.TIMEOUT, true, "Gemini answered 408");
        }
        if (status >= 500) {
            return new ModelCall.Failed(Reason.UNAVAILABLE, true, retryAfter(response),
                    "Gemini answered " + status);
        }
        if (status == 400) {
            return failed(Reason.BAD_RESPONSE, false, "Gemini refused the request (400)");
        }
        // 401, 403, 404 and the rest: a key, permission, region or model problem. Retrying cannot help, but
        // a fallback with another model or provider might.
        return failed(Reason.UNAVAILABLE, false, "Gemini answered " + status + " (check key, region and model)");
    }

    private String body(ModelTarget target, GenerationRequest request, int maxOutputTokens) {
        ObjectNode root = json.createObjectNode();
        if (!request.systemPrompt().isBlank()) {
            root.putObject("systemInstruction").putArray("parts").addObject().put("text", request.systemPrompt());
        }
        ObjectNode content = root.putArray("contents").addObject();
        content.put("role", "user");
        ArrayNode parts = content.putArray("parts");
        for (GenerationContextChunk chunk : request.contextChunks()) {
            parts.addObject().put("text", "Source " + chunk.kind() + " " + chunk.sourceId() + ":\n" + chunk.text());
        }
        parts.addObject().put("text", request.userText());
        ObjectNode generation = root.putObject("generationConfig");
        generation.put("maxOutputTokens", maxOutputTokens);
        if (!target.thinkingLevel().isEmpty()) {
            generation.putObject("thinkingConfig").put("thinkingLevel", target.thinkingLevel());
        }
        return json.writeValueAsString(root);
    }

    private ModelCall parse(String body) {
        JsonNode root;
        try {
            root = json.readTree(body == null ? "" : body);
        } catch (JacksonException exception) {
            return failed(Reason.BAD_RESPONSE, false, "Gemini answer was not JSON");
        }
        JsonNode candidates = root == null ? null : root.path("candidates");
        if (candidates == null || !candidates.isArray() || candidates.isEmpty()) {
            return failed(Reason.BAD_RESPONSE, false, "Gemini returned no candidate (blocked or empty)");
        }
        JsonNode parts = candidates.get(0).path("content").path("parts");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            JsonNode part = parts.get(i);
            if (!part.path("thought").asBoolean(false) && part.path("text").isString()) {
                text.append(part.path("text").asString());
            }
        }
        if (text.isEmpty()) {
            return failed(Reason.BAD_RESPONSE, false, "Gemini candidate had no text");
        }
        JsonNode usage = root.path("usageMetadata");
        int tokensOut = usage.path("candidatesTokenCount").asInt(0) + usage.path("thoughtsTokenCount").asInt(0);
        return new ModelCall.Answered(text.toString(), usage.path("promptTokenCount").asInt(0), tokensOut);
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After")
                .filter(value -> value.matches("[0-9]{1,4}"))
                .map(value -> Duration.ofSeconds(Long.parseLong(value)))
                .orElse(Duration.ZERO);
    }

    private static ModelCall failed(Reason reason, boolean retryable, String detail) {
        return new ModelCall.Failed(reason, retryable, Duration.ZERO, detail);
    }
}
