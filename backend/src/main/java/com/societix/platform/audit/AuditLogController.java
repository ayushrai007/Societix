package com.societix.platform.audit;

import com.societix.platform.BadRequestException;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audit-log")
@PreAuthorize("hasRole('AUDITOR')")
public class AuditLogController {

    private final AuditLogReader reader;

    public AuditLogController(AuditLogReader reader) {
        this.reader = reader;
    }

    @GetMapping
    public List<AuditLogReader.AuditEntry> entries(@RequestParam(defaultValue = "0") String after) {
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

    @GetMapping("/verification")
    public AuditLogReader.AuditVerification verification() {
        return reader.verify(RequestTenantContext.require());
    }

    private BadRequestException invalidCursor() {
        return new BadRequestException(
                "Validation failed", "The after cursor must be a non-negative chain position", "SOC-400-VALIDATION");
    }
}
