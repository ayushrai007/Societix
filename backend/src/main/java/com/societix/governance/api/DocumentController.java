package com.societix.governance.api;

import com.societix.governance.api.DocumentRequests.CreateDocument;
import com.societix.governance.api.DocumentRequests.PublishVersion;
import com.societix.governance.api.DocumentResponses.DocumentList;
import com.societix.governance.api.DocumentResponses.DocumentResponse;
import com.societix.governance.api.DocumentResponses.DownloadResponse;
import com.societix.governance.api.DocumentResponses.VersionResponse;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.SocietyDocument;
import com.societix.governance.internal.DocumentService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Versioned society documents (SOC-165), always in the request's verified society. Committee members
 * publish documents and new versions; readers see only documents in folders their roles may read,
 * and any other document answers {@code 404}.
 */
@RestController
@RequestMapping("/api/v1/documents")
public class DocumentController {

    private final DocumentService documents;
    private final IdempotentCommands idempotent;

    public DocumentController(DocumentService documents, IdempotentCommands idempotent) {
        this.documents = documents;
        this.idempotent = idempotent;
    }

    @PostMapping
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public ResponseEntity<DocumentResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateDocument request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceRequest.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/documents", idempotencyKey, List.of(actor, request),
                DocumentResponse.class, () -> {
                    DocumentResponse response = DocumentResponse.detail(documents.create(tenant, actor,
                            request.folderId(), request.kind(), request.title(), request.fileId(),
                            request.effectiveFrom(), request.note()));
                    return ResponseEntity.created(URI.create("/api/v1/documents/" + response.id())).body(response);
                });
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public DocumentList list(
            Authentication authentication,
            @RequestParam(required = false) UUID folderId,
            @RequestParam(required = false) DocumentKind kind,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return DocumentList.from(documents.list(RequestTenantContext.require(),
                GovernanceRequest.readableFolders(authentication), folderId, kind, cursor, Cursors.limit(limit)));
    }

    @GetMapping("/{documentId}")
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public DocumentResponse get(Authentication authentication, @PathVariable UUID documentId) {
        return DocumentResponse.detail(documents.get(RequestTenantContext.require(),
                GovernanceRequest.readableFolders(authentication), documentId));
    }

    @PostMapping("/{documentId}/versions")
    @PreAuthorize(GovernanceRequest.COMMITTEE)
    public ResponseEntity<VersionResponse> publishVersion(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID documentId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody PublishVersion request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceRequest.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/documents/{id}/versions", idempotencyKey,
                List.of(actor, documentId, request), VersionResponse.class, () -> {
                    SocietyDocument document = documents.publishVersion(tenant, actor, documentId,
                            request.expectedVersion(), request.fileId(), request.effectiveFrom(), request.note());
                    VersionResponse response = VersionResponse.from(document, document.latest().orElseThrow());
                    return ResponseEntity.created(URI.create(
                                    "/api/v1/documents/" + documentId + "/versions/" + response.version()))
                            .body(response);
                });
    }

    @GetMapping("/{documentId}/versions/{version}")
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public VersionResponse version(
            Authentication authentication, @PathVariable UUID documentId, @PathVariable long version) {
        SocietyDocument document = documents.get(RequestTenantContext.require(),
                GovernanceRequest.readableFolders(authentication), documentId);
        return VersionResponse.from(document, document.version(version)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document version was not found")));
    }

    /**
     * A five-minute download link for the version in force today, or for {@code version}. Every grant
     * is recorded in the access log.
     */
    @GetMapping("/{documentId}/download")
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public ResponseEntity<DownloadResponse> download(
            Authentication authentication,
            @PathVariable UUID documentId,
            @RequestParam(required = false) Long version) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(DownloadResponse.from(documents.download(RequestTenantContext.require(),
                        GovernanceRequest.readableFolders(authentication), documentId, version)));
    }
}
