package com.societix.copilot.internal;

import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationRequest;
import java.time.Duration;

/**
 * Provider {@code none}, and any provider without an API key: always abstains, with no network call. It
 * lets the application start, and every other module run, with no model configured.
 */
final class DisabledModelClient implements ModelClient {

    private final String detail;

    DisabledModelClient(String detail) {
        this.detail = detail;
    }

    @Override
    public ModelCall call(ModelTarget target, GenerationRequest request, int maxOutputTokens, Duration timeout) {
        return new ModelCall.Failed(GenerationFailure.Reason.DISABLED, false, Duration.ZERO, detail);
    }
}
