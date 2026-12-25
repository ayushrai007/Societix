package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.BlockKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** A new block, tower, wing or phase. {@code sortOrder} sets its place in lists; it defaults to 0. */
public record BlockRequest(@NotBlank @Size(max = 80) String name, @NotNull BlockKind kind, Integer sortOrder) {}
