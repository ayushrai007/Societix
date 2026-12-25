package com.societix.governance.api;

import com.societix.governance.domain.Notice;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/** Changes to a draft at {@code expectedVersion}; an absent field keeps its value. */
public record NoticeEditRequest(
        @NotNull Long expectedVersion,
        Notice.Kind kind,
        Notice.Audience audience,
        @Size(min = 1, max = 200) String title,
        @Size(min = 1, max = 20000) String bodyMarkdown,
        LocalDate expiresOn) {}
