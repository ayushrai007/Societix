package com.societix.governance.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** A correction of a published notice. Without a title it is "Correction: " and the original title. */
public record NoticeCorrectionRequest(@Size(max = 200) String title, @NotBlank @Size(max = 20000) String bodyMarkdown) {}
