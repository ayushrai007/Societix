package com.societix.platform.notification;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The record a notification is about, as a resource type and ID (SOC-32). The app turns it into a
 * screen; it is never a URL, so a notification cannot send a resident to an outside site.
 */
public record DeepLink(String resourceType, UUID resourceId) {

    private static final Pattern RESOURCE_TYPE = Pattern.compile("[a-z][a-z0-9_]{0,39}");

    public DeepLink {
        Objects.requireNonNull(resourceType, "resourceType must not be null");
        Objects.requireNonNull(resourceId, "resourceId must not be null");
        if (!RESOURCE_TYPE.matcher(resourceType).matches()) {
            throw new IllegalArgumentException("resourceType must be lower-case letters, digits or underscores");
        }
    }
}
