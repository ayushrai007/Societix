package com.societix.governance.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/** Request bodies of meeting minutes (SOC-168). {@code expectedVersion} is the minutes' current version. */
final class MinutesRequests {

    private MinutesRequests() {}

    /** The next revision of the text; {@code expectedVersion} is 0 for the meeting's first revision. */
    record SaveRevision(
            @NotNull @PositiveOrZero Long expectedVersion,
            @NotBlank @Size(max = 20_000) String bodyMarkdown,
            @Size(max = 500) String note) {}

    record Circulate(@NotNull @PositiveOrZero Long expectedVersion) {}

    /** {@code confirmingMeetingId} is the later meeting, already held, that confirmed the minutes. */
    record Confirm(@NotNull @PositiveOrZero Long expectedVersion, @NotNull UUID confirmingMeetingId) {}
}
