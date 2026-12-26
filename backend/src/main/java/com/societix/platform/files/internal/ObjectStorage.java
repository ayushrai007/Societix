package com.societix.platform.files.internal;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Where file bytes live. Objects are addressed by opaque keys. The local adapter signs the
 * society id into the upload URL so the receiver can check the pending row under RLS. The local-disk adapter is the only one today; a cloud adapter
 * implements the same six operations.
 */
interface ObjectStorage {

    /** A link that accepts one upload of {@code contentType}, at most {@code maxBytes} long. */
    SignedUrl uploadUrl(UUID tenantId, UUID key, String contentType, long maxBytes, Duration validFor);

    /** A link that serves the object as an attachment named {@code fileName}. */
    SignedUrl downloadUrl(UUID key, String contentType, String fileName, Duration validFor);

    /** The object's length in bytes, or -1 when nothing has been uploaded under the key. */
    long size(UUID key) throws IOException;

    InputStream open(UUID key) throws IOException;

    /**
     * Writes bytes that Societix produced itself (SOC-168) under a new key, all at once: a reader sees
     * either nothing or the whole object.
     *
     * @throws java.nio.file.FileAlreadyExistsException if the key already holds an object
     */
    void put(UUID key, byte[] content) throws IOException;

    /** Removes the object. Deleting a missing object succeeds. */
    void delete(UUID key) throws IOException;

    record SignedUrl(URI url, Instant expiresAt) {}
}
