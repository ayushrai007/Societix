package com.societix.helpdesk.domain;

import java.util.UUID;

/** A ticket category a society owns. A category with a {@code parentId} is a subcategory. */
public record Category(UUID id, UUID parentId, String name, boolean active) {}
