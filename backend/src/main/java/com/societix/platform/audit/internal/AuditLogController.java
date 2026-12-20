package com.societix.platform.audit.internal;

import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audit-log")
@PreAuthorize("hasRole('AUDITOR')")
public class AuditLogController {

    private final AuditLog reader;
    private final AccessLog accessLog;

    public AuditLogController(AuditLog reader, AccessLog accessLog) {
        this.reader = reader;
        this.accessLog = accessLog;
    }

    /** {@code ?limit=50&cursor=}: entries in chain order as {@code {items, nextCursor}} (SOC-50). */
    @GetMapping
    public CursorPage<AuditLog.Entry> entries(
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        int size = Cursors.limit(limit);
        String key = Cursors.decode(cursor);
        long after;
        try {
            after = key == null ? 0 : Long.parseLong(key);
        } catch (NumberFormatException exception) {
            throw Cursors.invalidCursor();
        }
        if (after < 0) {
            throw Cursors.invalidCursor();
        }
        List<AuditLog.Entry> rows = reader.page(RequestTenantContext.require(), after, size + 1);
        return CursorPage.of(rows, size, entry -> Long.toString(entry.position()));
    }

    @GetMapping("/checkpoint")
    @Transactional
    public ResponseEntity<AuditLog.Checkpoint> checkpoint(@AuthenticationPrincipal Jwt jwt) {
        UUID society = RequestTenantContext.require();
        // A downloaded file leaves the system, so it is recorded in the access log (SOC-144).
        accessLog.record(society, UUID.fromString(jwt.getClaimAsString("userId")), AccessLog.Kind.DOWNLOAD,
                null, null, "Audit checkpoint download");
        return reader.checkpoint(society)
                .map(checkpoint -> ResponseEntity.ok()
                        .cacheControl(CacheControl.noStore())
                        .header("Content-Disposition", "attachment; filename=\"audit-checkpoint.json\"")
                        .body(checkpoint))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/verification")
    public AuditLog.Verification verification(@Valid @RequestBody AuditLog.Checkpoint checkpoint) {
        return reader.verify(RequestTenantContext.require(), checkpoint);
    }
}
