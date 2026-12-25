package com.societix.governance.api;

import jakarta.validation.constraints.NotNull;

/** Publishes the draft if it is still at {@code expectedVersion}. */
public record NoticePublishRequest(@NotNull Long expectedVersion) {}
