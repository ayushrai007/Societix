package com.societix.governance.api;

import com.societix.governance.domain.MeetingType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;

/** A general meeting to schedule. {@code scheduledAt} is an ISO-8601 instant (stored in UTC). */
public record ScheduleMeetingRequest(
        @NotNull MeetingType type,
        @NotBlank @Size(max = 200) String title,
        @NotBlank @Size(max = 4000) String agenda,
        @NotBlank @Size(max = 300) String venue,
        @NotNull Instant scheduledAt) {}
