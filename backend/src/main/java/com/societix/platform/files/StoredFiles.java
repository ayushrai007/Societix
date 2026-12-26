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
     * Stores a file that Societix produced itself, such as the PDF of confirmed minutes (SOC-168), in
     * the caller's transaction. The bytes must be the declared allow-listed type of {@code purpose}. The
     * file is available at once, owned by no record yet and created by {@code createdBy}, who attaches
     * it with {@link #attach} as if they had uploaded it. If the transaction does not commit, the bytes
     * are removed again.
     *
     * @param createdBy the membership on whose behalf the file is produced
     * @throws IllegalArgumentException if the content is empty, too large, or not that type
     */
    Stored store(UUID tenantId, FilePurpose purpose, String contentType, byte[] content, UUID createdBy);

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
     * The expiry of a file attached to an owner, or null if its retention class has no deadline.
     * The caller must have checked the owning record and run inside a tenant transaction.
     */
    Instant expiresAt(UUID tenantId, UUID fileId, OwnerRecord owner);

    /** The owning record, for example {@code ("ticket", ticketId)}. */
    record OwnerRecord(String type, UUID id) {
        public OwnerRecord {
            if (type == null || !type.matches("[a-z][a-z0-9_]*") || id == null) {
                throw new IllegalArgumentException("An owner record needs a lower-case type and an id");
            }
        }
    }

    /** A file stored by {@link #store}: its id, the SHA-256 of its bytes in lower-case hex, and its length. */
    record Stored(UUID fileId, String sha256, long sizeBytes) {}

    /** A link that stops working at {@code expiresAt}, five minutes after it is issued. */
    record DownloadGrant(URI url, Instant expiresAt) {}
}
