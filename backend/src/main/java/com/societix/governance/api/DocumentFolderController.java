package com.societix.governance.api;

import com.societix.governance.api.DocumentRequests.CreateFolder;
import com.societix.governance.api.DocumentResponses.FolderList;
import com.societix.governance.api.DocumentResponses.FolderResponse;
import com.societix.governance.internal.DocumentService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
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

/**
 * Folders of society documents (SOC-165), always in the request's verified society. The secretary
 * creates folders and fixes their visibility; a caller sees only the folders their roles may read.
 */
@RestController
@RequestMapping("/api/v1/document-folders")
public class DocumentFolderController {

    private final DocumentService documents;
    private final IdempotentCommands idempotent;

    public DocumentFolderController(DocumentService documents, IdempotentCommands idempotent) {
        this.documents = documents;
        this.idempotent = idempotent;
    }

    @PostMapping
    @PreAuthorize(GovernanceRequest.SECRETARY)
    public ResponseEntity<FolderResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateFolder request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceRequest.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/document-folders", idempotencyKey, List.of(actor, request),
                FolderResponse.class, () -> {
                    FolderResponse response = FolderResponse.from(
                            documents.createFolder(tenant, actor, request.name(), request.visibility()));
                    return ResponseEntity.created(URI.create("/api/v1/document-folders/" + response.id()))
                            .body(response);
                });
    }

    @GetMapping
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public FolderList list(
            Authentication authentication,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return FolderList.from(documents.folders(RequestTenantContext.require(),
                GovernanceRequest.readableFolders(authentication), cursor, Cursors.limit(limit)));
    }

    @GetMapping("/{folderId}")
    @PreAuthorize(GovernanceRequest.DOCUMENT_READERS)
    public FolderResponse get(Authentication authentication, @PathVariable UUID folderId) {
        return FolderResponse.from(documents.folder(RequestTenantContext.require(),
                GovernanceRequest.readableFolders(authentication), folderId));
    }
}
