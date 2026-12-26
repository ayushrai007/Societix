package com.societix.platform.files.internal;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Keeps objects on a local disk and serves them through {@link LocalObjectController}, with links
 * this backend signs itself. For development and single-node deployments; a cloud adapter replaces it
 * by setting {@code societix.files.storage}.
 */
@Component
@ConditionalOnProperty(name = "societix.files.storage", havingValue = "local", matchIfMissing = true)
class LocalDiskObjectStorage implements ObjectStorage {

    static final String PATH = "/files/local/";

    private final Path root;
    private final String publicBaseUrl;
    private final UrlSigner signer;

    LocalDiskObjectStorage(
            @Value("${societix.files.local.root:${java.io.tmpdir}/societix-files}") Path root,
            @Value("${societix.files.public-base-url:http://localhost:8080}") String publicBaseUrl,
            UrlSigner signer) {
        this.root = root.toAbsolutePath().normalize();
        this.publicBaseUrl = publicBaseUrl;
        this.signer = signer;
    }

    @Override
    public SignedUrl uploadUrl(UUID tenantId, UUID key, String contentType, long maxBytes, Duration validFor) {
        Instant expiresAt = Instant.now().plus(validFor);
        long expires = expiresAt.getEpochSecond();
        URI url = UriComponentsBuilder.fromUriString(publicBaseUrl).path(PATH + key)
                .queryParam("expires", expires)
                .queryParam("tenant", tenantId)
                .queryParam("max", maxBytes)
                .queryParam("type", contentType)
                .queryParam("sig", signer.sign("PUT", tenantId, key, expires, maxBytes, contentType))
                .build().encode().toUri();
        return new SignedUrl(url, Instant.ofEpochSecond(expires));
    }

    @Override
    public SignedUrl downloadUrl(UUID key, String contentType, String fileName, Duration validFor) {
        long expires = Instant.now().plus(validFor).getEpochSecond();
        URI url = UriComponentsBuilder.fromUriString(publicBaseUrl).path(PATH + key)
                .queryParam("expires", expires)
                .queryParam("type", contentType)
                .queryParam("name", fileName)
                .queryParam("sig", signer.sign("GET", key, expires, contentType, fileName))
                .build().encode().toUri();
        return new SignedUrl(url, Instant.ofEpochSecond(expires));
    }

    @Override
    public long size(UUID key) throws IOException {
        Path path = location(key);
        return Files.isRegularFile(path) ? Files.size(path) : -1;
    }

    @Override
    public InputStream open(UUID key) throws IOException {
        return Files.newInputStream(location(key));
    }

    @Override
    public void write(UUID key, byte[] content) throws IOException {
        // Written beside its final place and moved, so a reader never sees half a file.
        Path temporary = temporaryPath(key);
        try {
            Files.write(temporary, content);
            Files.move(temporary, location(key), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void delete(UUID key) throws IOException {
        Files.deleteIfExists(location(key));
    }

    /** The object's final location. The key is a UUID, so it cannot name a path outside the root. */
    Path location(UUID key) {
        String name = key.toString();
        return root.resolve(name.substring(0, 2)).resolve(name);
    }

    Path temporaryPath(UUID key) throws IOException {
        Path directory = Files.createDirectories(location(key).getParent());
        return Files.createTempFile(directory, key + ".", ".part");
    }
}
