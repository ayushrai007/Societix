package com.societix.platform.files.internal;

import com.societix.platform.error.ProblemResponse;
import com.societix.platform.files.internal.StoredFileService.StoredFile;
import com.societix.platform.files.internal.StoredFileService.Upload;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Uploads (SOC-52), always in the request's verified society. These endpoints return a file's
 * status and an upload link, never its content or a download link: a file is downloaded only
 * through the record that owns it.
 */
@RestController
@RequestMapping("/api/v1/uploads")
class UploadController {

    private static final String MEMBERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'OWNER', 'TENANT', 'GUARD')";

    private final StoredFileService files;

    UploadController(StoredFileService files) {
        this.files = files;
    }

    @PostMapping
    @PreAuthorize(MEMBERS)
    ResponseEntity<UploadResponse> begin(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody UploadRequest request) {
        Upload upload = files.begin(RequestTenantContext.require(), userId(jwt), request.purpose(),
                request.contentType(), request.size(), idempotencyKey);
        UploadResponse body = UploadResponse.of(upload.file(), upload);
        return ResponseEntity.created(URI.create("/api/v1/uploads/" + body.fileId())).body(body);
    }

    @GetMapping("/{fileId}")
    @PreAuthorize(MEMBERS)
    UploadResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID fileId) {
        return UploadResponse.of(files.get(RequestTenantContext.require(), userId(jwt), fileId), null);
    }

    @PostMapping("/{fileId}/complete")
    @PreAuthorize(MEMBERS)
    UploadResponse complete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID fileId) {
        return UploadResponse.of(files.complete(RequestTenantContext.require(), userId(jwt), fileId), null);
    }

    @ExceptionHandler(FileProblem.class)
    ResponseEntity<ProblemResponse> problem(FileProblem problem, HttpServletRequest request) {
        return ResponseEntity.status(problem.status())
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(new ProblemResponse("https://errors.societix.dev/" + problem.code().toLowerCase(),
                        problem.title(), problem.status(), problem.getMessage(), request.getRequestURI(),
                        problem.code(), List.of()));
    }

    private static UUID userId(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getClaimAsString("userId"));
        } catch (IllegalArgumentException | NullPointerException _) {
            throw new AccessDeniedException("A valid society user is required");
        }
    }

    record UploadRequest(@NotBlank String purpose, @NotBlank String contentType, @NotNull Long size) {}

    record UploadResponse(UUID fileId, String status, String purpose, String contentType, long sizeBytes,
                          long maxSizeBytes, String retentionClass, Instant deleteAfter, String sha256,
                          String rejectionReason, UploadLink upload) {

        static UploadResponse of(StoredFile file, Upload upload) {
            return new UploadResponse(file.id(), file.status().name(), file.purpose().name(), file.declaredType(),
                    file.sizeBytes(), file.purpose().maxBytes(), file.retentionClass().name(), file.deleteAfter(),
                    file.sha256(), file.rejectionReason(),
                    upload == null || upload.link() == null ? null : new UploadLink("PUT", upload.link().url(),
                            Map.of("Content-Type", file.declaredType()), upload.link().expiresAt()));
        }
    }

    /** Where and how to send the bytes: one request, with exactly these headers, before it expires. */
    record UploadLink(String method, URI url, Map<String, String> headers, Instant expiresAt) {}
}
