package com.societix.platform.notification;

/**
 * How one resident is reached: {@code preferredChannel} is the resident's choice (or the default) and
 * {@code firstChannel} is the channel delivery actually starts on. They differ only when the preferred
 * channel's provider has become unavailable since it was chosen.
 */
public record ResidentDelivery(String preferredChannel, String firstChannel) {}
