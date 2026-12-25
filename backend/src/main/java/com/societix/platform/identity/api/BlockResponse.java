package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.BlockKind;
import java.util.UUID;

public record BlockResponse(UUID blockId, String name, BlockKind kind, int sortOrder) {}
