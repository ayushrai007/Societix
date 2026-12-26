package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/** A folder of society documents and who may read them (SOC-165). Folders never change. */
public record DocumentFolder(UUID id, String name, FolderVisibility visibility, UUID createdBy, Instant createdAt) {}
