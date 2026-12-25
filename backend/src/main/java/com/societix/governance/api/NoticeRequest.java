package com.societix.governance.api;

import com.societix.governance.domain.Notice;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/** A new notice draft (SOC-166). The body is Markdown; see the allow-list in docs/api/notices.md. */
public record NoticeRequest(
        @NotNull Notice.Kind kind,
        @NotNull Notice.Audience audience,
        @NotBlank @Size(max = 200) String title,
        @NotBlank @Size(max = 20000) String bodyMarkdown,
        LocalDate expiresOn) {}
