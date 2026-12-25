package com.societix.platform.audit.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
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

    private static final Pattern RESOURCE_TYPE = Pattern.compile("[a-z][a-z0-9_]{0,39}");

    private final AuditLog reader;
    private final AccessLog accessLog;

    public AuditLogController(AuditLog reader, AccessLog accessLog) {
        this.reader = reader;
        this.accessLog = accessLog;
    }

    /** {@code ?limit=50&cursor=}: entries in chain order as {@code {items, nextCursor}} (SOC-50). */
    @GetMapping
    public CursorPage<AuditLog.Entry> entries(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) UUID resourceId,
            @RequestParam(required = false) UUID actorMembershipId,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to) {
        // SOC-42: filters narrow the request society's chain; they never name another society.
        if (resourceType != null && !RESOURCE_TYPE.matcher(resourceType).matches()) {
            throw new BadRequestException("Validation failed", "resourceType is not a known form", null);
        }
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BadRequestException("Validation failed", "from must be before to", null);
        }
        AuditLog.Filter filter = new AuditLog.Filter(resourceType, resourceId, actorMembershipId, from, to);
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
        List<AuditLog.Entry> rows = reader.page(RequestTenantContext.require(), filter, after, size + 1);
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
