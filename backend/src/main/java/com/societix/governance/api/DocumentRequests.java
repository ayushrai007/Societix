package com.societix.governance.api;

import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.FolderVisibility;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.UUID;

/** Request bodies of the society document repository (SOC-165). */
final class DocumentRequests {

    private DocumentRequests() {}

    record CreateFolder(@NotBlank @Size(max = 100) String name, @NotNull FolderVisibility visibility) {}

    /**
     * A new document and its first version. {@code fileId} is an available {@code DOCUMENT} upload of the
     * caller's. {@code effectiveFrom} is a society-local date; it is required for a {@code BYLAW} and
     * defaults to the society's today otherwise.
     */
    record CreateDocument(
            @NotNull UUID folderId,
            @NotNull DocumentKind kind,
            @NotBlank @Size(max = 200) String title,
            @NotNull UUID fileId,
            LocalDate effectiveFrom,
            @Size(max = 500) String note) {}

    /** The next version of a document; {@code expectedVersion} is the document's current {@code version}. */
    record PublishVersion(
            @NotNull @PositiveOrZero Long expectedVersion,
            @NotNull UUID fileId,
            LocalDate effectiveFrom,
            @Size(max = 500) String note) {}
}
