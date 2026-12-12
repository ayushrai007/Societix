package com.societix.platform.notification.api;

import jakarta.validation.constraints.NotBlank;

/** The channel a resident wants notifications on first: {@code in-app}, {@code whatsapp} or {@code sms}. */
public record NotificationPreferenceRequest(@NotBlank String channel) {}
