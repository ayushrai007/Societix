package com.societix.platform.files.internal;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The local storage adapter's transfer endpoint. A request carries no user token: the signature on
 * the link authenticates the transfer. Only a signed tenant can select a pending upload for publication.
 */
@RestController
@RequestMapping(LocalDiskObjectStorage.PATH + "{key}")
@ConditionalOnProperty(name = "societix.files.storage", havingValue = "local", matchIfMissing = true)
class LocalObjectController {

    private final LocalDiskObjectStorage storage;
    private final UrlSigner signer;
    private final PendingUploadPublisher publisher;

    LocalObjectController(LocalDiskObjectStorage storage, UrlSigner signer, PendingUploadPublisher publisher) {
        this.storage = storage;
        this.signer = signer;
        this.publisher = publisher;
    }

    @PutMapping
    ResponseEntity<Void> upload(
            @PathVariable UUID key,
            @RequestParam long expires,
            @RequestParam UUID tenant,
            @RequestParam long max,
            @RequestParam String type,
            @RequestParam String sig,
            HttpServletRequest request) throws IOException {
        requireValid(expires, signer.matches(sig, "PUT", tenant, key, expires, max, type));
        if (!sameType(type, request.getContentType())) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type must be " + type);
        }
        if (request.getContentLengthLong() > max) {
            throw tooLarge(max);
        }
        Path temporary = storage.temporaryPath(key);
        try {
            copy(request.getInputStream(), temporary, max);
            publisher.publish(tenant, key, temporary);
        } catch (FileAlreadyExistsException _) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This upload link was already used");
        } finally {
            Files.deleteIfExists(temporary);
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping
    ResponseEntity<Resource> download(
            @PathVariable UUID key,
            @RequestParam long expires,
            @RequestParam String type,
            @RequestParam String name,
            @RequestParam String sig) {
        requireValid(expires, signer.matches(sig, "GET", key, expires, type, name));
        Path path = storage.location(key);
        if (!Files.isRegularFile(path)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File was not found");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(type))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(new FileSystemResource(path));
    }

    private static void requireValid(long expires, boolean signatureMatches) {
        // One answer for a bad signature and an expired link, so a caller learns nothing from it.
        if (!signatureMatches || Instant.now().getEpochSecond() > expires) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The file link is invalid or has expired");
        }
    }

    private static boolean sameType(String expected, String actual) {
        try {
            return actual != null && MediaType.parseMediaType(expected).equalsTypeAndSubtype(MediaType.parseMediaType(actual));
        } catch (InvalidMediaTypeException _) {
            return false;
        }
    }

    private static void copy(InputStream input, Path target, long max) throws IOException {
        byte[] buffer = new byte[8192];
        long written = 0;
        try (OutputStream output = Files.newOutputStream(target)) {
            for (int read; (read = input.read(buffer)) != -1; ) {
                written += read;
                if (written > max) {
                    throw tooLarge(max);
                }
                output.write(buffer, 0, read);
            }
        }
        if (written == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The upload is empty");
        }
    }

    private static ResponseStatusException tooLarge(long max) {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "The upload is larger than " + max + " bytes");
    }
}
