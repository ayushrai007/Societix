package com.societix.platform.accesslog;

import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The request society's access log, oldest first, for auditors only (SOC-144). */
@RestController
@PreAuthorize("hasRole('AUDITOR')")
public class AccessLogController {

    private final AccessLog accessLog;

    public AccessLogController(AccessLog accessLog) {
        this.accessLog = accessLog;
    }

    @GetMapping("/api/v1/access-log")
    public CursorPage<AccessLog.Entry> entries(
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
        List<AccessLog.Entry> rows = accessLog.page(RequestTenantContext.require(), after, size + 1);
        return CursorPage.of(rows, size, entry -> Long.toString(entry.id()));
    }
}
