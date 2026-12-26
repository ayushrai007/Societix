package com.societix.governance.api;

import com.societix.governance.domain.DocumentFolder;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.DocumentVersion;
import com.societix.governance.domain.FolderVisibility;
import com.societix.governance.domain.SocietyDocument;
import com.societix.governance.domain.VersionStatus;
import com.societix.governance.internal.DocumentService.Download;
import com.societix.platform.paging.CursorPage;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Response bodies of the society document repository (SOC-165). No body carries file content. */
final class DocumentResponses {

    private DocumentResponses() {}

    record FolderResponse(UUID id, String name, FolderVisibility visibility, UUID createdBy, Instant createdAt) {
        static FolderResponse from(DocumentFolder folder) {
            return new FolderResponse(folder.id(), folder.name(), folder.visibility(), folder.createdBy(),
                    folder.createdAt());
        }
    }

    record FolderList(List<FolderResponse> items, String nextCursor) {
        static FolderList from(CursorPage<DocumentFolder> page) {
            return new FolderList(page.items().stream().map(FolderResponse::from).toList(), page.nextCursor());
        }
    }

    /**
     * One version. It is in force from {@code effectiveFrom} until {@code effectiveUntil} (exclusive;
     * null while no later version exists). {@code supersededBy} is the id of the next version.
     */
    record VersionResponse(
            UUID id,
            long version,
            VersionStatus status,
            LocalDate effectiveFrom,
            LocalDate effectiveUntil,
            UUID supersededBy,
            Long supersededByVersion,
            Instant supersededAt,
            String note,
            UUID fileId,
            UUID publishedBy,
            Instant publishedAt) {

        static VersionResponse from(SocietyDocument document, DocumentVersion version) {
            Long next = version.supersededBy() == null ? null : version.number() + 1;
            return new VersionResponse(version.id(), version.number(), document.status(version),
                    version.effectiveFrom(), document.effectiveUntil(version), version.supersededBy(), next,
                    version.supersededAt(), version.note(), version.fileId(), version.publishedBy(),
                    version.publishedAt());
        }
    }

    /** A document: {@code version} is its newest version's number and the next command's expectedVersion. */
    record DocumentResponse(
            UUID id,
            UUID folderId,
            FolderVisibility visibility,
            DocumentKind kind,
            String title,
            long version,
            VersionResponse inForce,
            VersionResponse latest,
            List<VersionResponse> versions,
            UUID createdBy,
            Instant createdAt,
            Instant updatedAt) {

        /** With every version, oldest first. */
        static DocumentResponse detail(SocietyDocument document) {
            return of(document, document.versions().stream().map(v -> VersionResponse.from(document, v)).toList());
        }

        /** For lists: the in-force and newest versions only; {@code versions} is null. */
        static DocumentResponse summary(SocietyDocument document) {
            return of(document, null);
        }

        private static DocumentResponse of(SocietyDocument document, List<VersionResponse> versions) {
            return new DocumentResponse(document.id(), document.folderId(), document.visibility(), document.kind(),
                    document.title(), document.version(),
                    document.inForce().map(v -> VersionResponse.from(document, v)).orElse(null),
                    document.latest().map(v -> VersionResponse.from(document, v)).orElse(null),
                    versions, document.createdBy(), document.createdAt(), document.updatedAt());
        }
    }

    record DocumentList(List<DocumentResponse> items, String nextCursor) {
        static DocumentList from(CursorPage<SocietyDocument> page) {
            return new DocumentList(page.items().stream().map(DocumentResponse::summary).toList(), page.nextCursor());
        }
    }

    /** A download link for one version; it stops working at {@code expiresAt}, five minutes after issue. */
    record DownloadResponse(UUID documentId, long version, URI url, Instant expiresAt) {
        static DownloadResponse from(Download download) {
            return new DownloadResponse(download.documentId(), download.version(), download.grant().url(),
                    download.grant().expiresAt());
        }
    }
}
