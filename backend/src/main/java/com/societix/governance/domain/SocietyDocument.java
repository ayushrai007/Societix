package com.societix.governance.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A society document with its versions, oldest first (SOC-165). {@code version} is the number of the
 * newest version. {@code today} is the society-local date the statuses are worked out for.
 */
public record SocietyDocument(
        UUID id,
        UUID folderId,
        FolderVisibility visibility,
        DocumentKind kind,
        String title,
        long version,
        UUID createdBy,
        Instant createdAt,
        Instant updatedAt,
        List<DocumentVersion> versions,
        LocalDate today) {

    public SocietyDocument {
        versions = List.copyOf(versions);
    }

    /** The newest version whose effective date has been reached, if any has. */
    public Optional<DocumentVersion> inForce() {
        return versions.reversed().stream().filter(v -> !v.effectiveFrom().isAfter(today)).findFirst();
    }

    public Optional<DocumentVersion> latest() {
        return versions.isEmpty() ? Optional.empty() : Optional.of(versions.getLast());
    }

    public Optional<DocumentVersion> version(long number) {
        return versions.stream().filter(v -> v.number() == number).findFirst();
    }

    /** The day the version stops being in force: the next version's effective date, or null. */
    public LocalDate effectiveUntil(DocumentVersion version) {
        return version(version.number() + 1).map(DocumentVersion::effectiveFrom).orElse(null);
    }

    public VersionStatus status(DocumentVersion version) {
        if (version.effectiveFrom().isAfter(today)) {
            return VersionStatus.UPCOMING;
        }
        return inForce().map(DocumentVersion::number).filter(n -> n == version.number()).isPresent()
                ? VersionStatus.IN_FORCE
                : VersionStatus.SUPERSEDED;
    }
}
