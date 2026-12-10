package com.societix.platform.audit.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.List;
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

    public AuditLogController(AuditLog reader) {
        this.reader = reader;
    }

    @GetMapping
    public List<AuditLog.Entry> entries(@RequestParam(defaultValue = "0") String after) {
        long position;
        try {
            position = Long.parseLong(after);
        } catch (NumberFormatException exception) {
            throw invalidCursor();
        }
        if (position < 0) {
            throw invalidCursor();
        }
        return reader.page(RequestTenantContext.require(), position);
    }

    @GetMapping("/checkpoint")
    public ResponseEntity<AuditLog.Checkpoint> checkpoint() {
        return reader.checkpoint(RequestTenantContext.require())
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

    private BadRequestException invalidCursor() {
        return new BadRequestException(
                "Validation failed", "The after cursor must be a non-negative chain position", "SOC-400-VALIDATION");
    }
}
