package com.societix.platform.files.internal;

import com.societix.platform.error.ProblemResponse;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.internal.StoredFileService.StoredFile;
import com.societix.platform.files.internal.StoredFileService.Upload;
import com.societix.platform.files.internal.StoredFileService.Uploader;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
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
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'OWNER', 'TENANT', 'GUARD', "
                    + "'FACILITY_MANAGER', 'ACCOUNTANT')";

    private final StoredFileService files;

    UploadController(StoredFileService files) {
        this.files = files;
    }

    @PostMapping
    @PreAuthorize(MEMBERS)
    ResponseEntity<UploadResponse> begin(
            Authentication authentication,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody UploadRequest request) {
        Upload upload = files.begin(RequestTenantContext.require(), uploader(authentication), request.purpose(),
                request.contentType(), request.size(), idempotencyKey);
        UploadResponse body = UploadResponse.of(upload.file(), upload);
        var response = ResponseEntity.created(URI.create("/api/v1/uploads/" + body.fileId()));
        if (upload.replayed()) {
            response.header(IdempotentCommands.REPLAYED_HEADER, "true");
        }
        return response.body(body);
    }

    @GetMapping("/{fileId}")
    @PreAuthorize(MEMBERS)
    UploadResponse get(Authentication authentication, @PathVariable UUID fileId) {
        return UploadResponse.of(files.get(RequestTenantContext.require(), uploader(authentication), fileId), null);
    }

    @PostMapping("/{fileId}/complete")
    @PreAuthorize(MEMBERS)
    UploadResponse complete(Authentication authentication, @PathVariable UUID fileId) {
        return UploadResponse.of(files.complete(RequestTenantContext.require(), uploader(authentication), fileId), null);
    }

    @ExceptionHandler(FileProblem.class)
    ResponseEntity<ProblemResponse> problem(FileProblem problem, HttpServletRequest request) {
        return ProblemResponse.entity(problem.code(), null, null, problem.getMessage(), request);
    }

    private static Uploader uploader(Authentication authentication) {
        UUID actor = RequestTenantContext.actorIdentity()
                .orElseThrow(() -> new AccessDeniedException("A verified society user is required"));
        EnumSet<FilePurpose> purposes = EnumSet.noneOf(FilePurpose.class);
        for (var authority : authentication.getAuthorities()) {
            switch (authority.getAuthority()) {
                case "ROLE_FACILITY_MANAGER" -> purposes.add(FilePurpose.TICKET_PHOTO);
                case "ROLE_ACCOUNTANT" -> purposes.add(FilePurpose.RECEIPT_PROOF);
                case "ROLE_SECRETARY", "ROLE_TREASURER", "ROLE_COMMITTEE_MEMBER", "ROLE_OWNER",
                        "ROLE_TENANT", "ROLE_GUARD" -> purposes.addAll(EnumSet.allOf(FilePurpose.class));
            }
        }
        return new Uploader(actor, purposes);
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
