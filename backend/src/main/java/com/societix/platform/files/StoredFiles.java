package com.societix.platform.files;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

/**
 * How a module uses private files. A file is uploaded through {@code /api/v1/uploads}, attached to
 * the record that owns it, and from then on downloaded only through that record.
 */
public interface StoredFiles {

    /**
     * Makes {@code owner} the owner of an uploaded file, in the caller's transaction, and starts the
     * retention period of its purpose. Attaching the same file to the same owner again is a no-op.
     *
     * @param uploadedBy the membership that uploaded the file; only the uploader can attach it
     * @throws com.societix.platform.BadRequestException if the file is not an available, unattached
     *     file of this purpose uploaded by that membership in this society
     */
    void attach(UUID tenantId, UUID fileId, FilePurpose purpose, OwnerRecord owner, UUID uploadedBy);

    /**
     * A download link for a file that {@code owner} owns. The caller must already have checked that
     * the requester may read the owning record. A verified identity and a writable transaction are
     * needed to log the grant for the requesting member. A failed log write prevents issuance.
     *
     * @throws org.springframework.web.server.ResponseStatusException 404 if the owner has no such
     *     available file
     */
    DownloadGrant grant(UUID tenantId, UUID fileId, OwnerRecord owner);

    /**
     * Stores a file Societix itself produced, such as a report export, already owned by {@code owner}
     * and available, in the caller's transaction. Its retention period starts now.
     *
     * @param createdBy the membership the file was produced for
     * @throws IllegalArgumentException if the purpose does not allow the content type or the size
     */
    Stored store(UUID tenantId, FilePurpose purpose, String contentType, byte[] content, OwnerRecord owner,
                 UUID createdBy);

    /** A stored file. {@code deleteAfter} is null when the file is kept until its owner removes it. */
    record Stored(UUID fileId, String sha256, Instant deleteAfter) {}

    /** The owning record, for example {@code ("ticket", ticketId)}. */
    record OwnerRecord(String type, UUID id) {
        public OwnerRecord {
            if (type == null || !type.matches("[a-z][a-z0-9_]*") || id == null) {
                throw new IllegalArgumentException("An owner record needs a lower-case type and an id");
            }
        }
    }

    /** A link that stops working at {@code expiresAt}, five minutes after it is issued. */
    record DownloadGrant(URI url, Instant expiresAt) {}
}
