package com.societix.platform.files.internal;

import com.societix.platform.identity.domain.TenantSql;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Serialize the final move with completion, competing PUTs and retention, after streaming the body. */
@Component
@ConditionalOnProperty(name = "societix.files.storage", havingValue = "local", matchIfMissing = true)
class PendingUploadPublisher {

    private final TenantSql tenantSql;
    private final JdbcTemplate jdbc;
    private final LocalDiskObjectStorage storage;

    PendingUploadPublisher(TenantSql tenantSql, JdbcTemplate jdbc, LocalDiskObjectStorage storage) {
        this.tenantSql = tenantSql;
        this.jdbc = jdbc;
        this.storage = storage;
    }

    @Transactional
    public void publish(UUID tenant, UUID key, Path temporary) throws IOException {
        tenantSql.setTenant(tenant);
        if (jdbc.queryForList("""
                SELECT id FROM stored_file WHERE tenant_id = ? AND object_key = ?
                    AND status = 'PENDING_UPLOAD' AND delete_after > now() FOR UPDATE
                """, UUID.class, tenant, key).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This file is no longer waiting for an upload");
        }
        Files.move(temporary, storage.location(key));
    }
}
