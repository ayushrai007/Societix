package com.societix.platform.files.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.accesslog.AccessLog;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.FilePurpose.ContentTypes;
import com.societix.platform.files.RetentionClass;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.files.internal.FileScanner.Verdict;
import com.societix.platform.files.internal.ObjectStorage.SignedUrl;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.tenancy.RequestTenantContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Private files (SOC-52). A member asks for an upload link, sends the bytes to object storage, and
 * completes the upload, which scans it. The file is then attached to the record that owns it and is
 * downloadable only through that record, as a five-minute grant.
 *
 * <p>File names, bytes and links are never logged, and no file name is stored.
 */
@Service
class StoredFileService implements StoredFiles {

    static final Duration UPLOAD_LINK = Duration.ofMinutes(15);
    static final Duration DOWNLOAD_GRANT = Duration.ofMinutes(5);
    /** How long a file that no record owns is kept: abandoned, unattached and rejected uploads. */
    static final Duration UNOWNED = Duration.ofHours(24);

    private static final String TOO_LARGE = "TOO_LARGE";
    private static final String SELECT_FILE = "SELECT id, purpose, declared_type, sniffed_type, size_bytes, sha256,"
            + " status, rejection_reason, retention_class, delete_after, object_key, created_by, created_at"
            + " FROM stored_file WHERE tenant_id = ?";
    private static final String SELECT_OWN = SELECT_FILE + " AND id = ? AND created_by = ? AND status <> 'DELETED'";
    private static final String INSERT_FILE = """
            INSERT INTO stored_file (tenant_id, id, purpose, declared_type, size_bytes, retention_class,
                delete_after, object_key, created_by, idempotency_key)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, created_by, idempotency_key) DO NOTHING
            """;
    private static final String MARK_AVAILABLE = """
            UPDATE stored_file SET status = 'AVAILABLE', sniffed_type = ?, size_bytes = ?, sha256 = ?
            WHERE tenant_id = ? AND id = ? AND status = 'SCANNING'
            """;
    private static final String MARK_REJECTED = """
            UPDATE stored_file SET status = 'REJECTED', rejection_reason = ?, sniffed_type = ?, delete_after = ?
            WHERE tenant_id = ? AND id = ? AND status = 'SCANNING'
            """;
    private static final Map<String, String> EXTENSIONS = Map.of(
            ContentTypes.PDF, "pdf", ContentTypes.JPEG, "jpg", ContentTypes.PNG, "png",
            ContentTypes.WEBP, "webp", ContentTypes.CSV, "csv", ContentTypes.XLSX, "xlsx");

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final ObjectStorage storage;
    private final FileScanner scanner;
    private final AccessLog accessLog;
    private final TransactionTemplate transactions;

    StoredFileService(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships, ObjectStorage storage,
                      FileScanner scanner, AccessLog accessLog, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.storage = storage;
        this.scanner = scanner;
        this.accessLog = accessLog;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record StoredFile(UUID id, FilePurpose purpose, String declaredType, String sniffedType, long sizeBytes,
                      String sha256, FileStatus status, String rejectionReason, RetentionClass retentionClass,
                      Instant deleteAfter, UUID objectKey, UUID createdBy, Instant createdAt) {}

    /** A file and, while it still waits for its bytes, the link to send them to. */
    record Upload(StoredFile file, SignedUrl link, boolean replayed) {}

    record Uploader(UUID userId, Set<FilePurpose> purposes) {
        void require(FilePurpose purpose) {
            if (!purposes.contains(purpose)) {
                throw new AccessDeniedException("This role cannot upload files for that purpose");
            }
        }
    }

    /**
     * Records the intended upload and issues its link. With an {@code idempotencyKey}, repeating the
     * same request returns the same file rather than creating another.
     */
    Upload begin(UUID tenantId, Uploader uploader, String purposeName, String contentType, long size, String idempotencyKey) {
        FilePurpose purpose = purpose(purposeName);
        if (!purpose.clientUpload()) {
            throw FileProblem.invalid("A " + purpose + " file is created by Societix and cannot be uploaded");
        }
        uploader.require(purpose);
        if (!purpose.allows(contentType)) {
            throw FileProblem.invalid("Content type " + contentType + " is not allowed for " + purpose);
        }
        if (size < 1 || size > purpose.maxBytes()) {
            throw FileProblem.invalid("A " + purpose + " file must be between 1 and " + purpose.maxBytes() + " bytes");
        }
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 200)) {
            throw FileProblem.invalid("Idempotency-Key must contain between 1 and 200 characters");
        }
        record Creation(StoredFile file, boolean replayed) {}
        Creation creation = transactions.execute(status -> {
            UUID id = UUID.randomUUID();
            tenantSql.setTenant(tenantId);
            UUID member = member(tenantId, uploader.userId());
            int inserted = jdbc.update(INSERT_FILE, tenantId, id, purpose.name(), contentType, size, purpose.retentionClass().name(),
                    Timestamp.from(Instant.now().plus(UNOWNED)), UUID.randomUUID(), member, idempotencyKey);
            if (inserted == 1) {
                return new Creation(find(tenantId, id).orElseThrow(), false);
            }
            StoredFile earlier = jdbc.query(
                    SELECT_FILE + " AND created_by = ? AND idempotency_key = ?", StoredFileService::map,
                    tenantId, member, idempotencyKey).getFirst();
            if (earlier.purpose() != purpose || !earlier.declaredType().equals(contentType)
                    || (earlier.status() == FileStatus.PENDING_UPLOAD && earlier.sizeBytes() != size)) {
                throw FileProblem.idempotencyConflict();
            }
            return new Creation(earlier, true);
        });
        StoredFile file = creation.file();
        SignedUrl link = file.status() == FileStatus.PENDING_UPLOAD
                ? storage.uploadUrl(tenantId, file.objectKey(), file.declaredType(), file.sizeBytes(), UPLOAD_LINK)
                : null;
        return new Upload(file, link, creation.replayed());
    }

    /** The uploader's own file. Anyone else gets 404, so a file id reveals nothing. */
    StoredFile get(UUID tenantId, Uploader uploader, UUID fileId) {
        return transactions.execute(status -> {
            tenantSql.setTenant(tenantId);
            StoredFile file = own(tenantId, member(tenantId, uploader.userId()), fileId, false);
            uploader.require(file.purpose());
            return file;
        });
    }

    /**
     * Scans the uploaded bytes and makes the file AVAILABLE or REJECTED. Safe to repeat: a finished
     * file is returned as it is, and a file left in SCANNING by a failure is scanned again.
     */
    StoredFile complete(UUID tenantId, Uploader uploader, UUID fileId) {
        StoredFile file = transactions.execute(status -> {
            tenantSql.setTenant(tenantId);
            StoredFile current = own(tenantId, member(tenantId, uploader.userId()), fileId, true);
            uploader.require(current.purpose());
            if (current.status() == FileStatus.AVAILABLE || current.status() == FileStatus.REJECTED) {
                return current;
            }
            if (size(current) < 0) {
                throw FileProblem.conflict("Upload the file before completing it");
            }
            jdbc.update("UPDATE stored_file SET status = 'SCANNING' WHERE tenant_id = ? AND id = ?", tenantId, fileId);
            return find(tenantId, fileId).orElseThrow();
        });
        if (file.status() != FileStatus.SCANNING) {
            return file;
        }
        // The scan reads the whole object, so it runs outside a database transaction.
        Scan scan = scan(file);
        return transactions.execute(status -> {
            tenantSql.setTenant(tenantId);
            if (scan.rejection() == null) {
                jdbc.update(MARK_AVAILABLE, scan.sniffedType(), scan.size(), scan.sha256(), tenantId, fileId);
            } else {
                jdbc.update(MARK_REJECTED, scan.rejection(), scan.sniffedType(), Timestamp.from(Instant.now().plus(UNOWNED)),
                        tenantId, fileId);
            }
            return find(tenantId, fileId).orElseThrow();
        });
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void attach(UUID tenantId, UUID fileId, FilePurpose purpose, OwnerRecord owner, UUID uploadedBy) {
        tenantSql.setTenant(tenantId);
        Instant deleteAfter = purpose.retentionClass().deleteAfter(Instant.now());
        int attached = jdbc.update("""
                UPDATE stored_file SET owner_record_type = ?, owner_record_id = ?,
                    delete_after = CAST(? AS timestamptz)
                WHERE tenant_id = ? AND id = ? AND purpose = ? AND status = 'AVAILABLE' AND created_by = ?
                    AND owner_record_id IS NULL
                """, owner.type(), owner.id(), deleteAfter == null ? null : Timestamp.from(deleteAfter),
                tenantId, fileId, purpose.name(), uploadedBy);
        if (attached == 0 && owned(tenantId, fileId, owner).isEmpty()) {
            throw new BadRequestException("Validation failed",
                    "The file cannot be attached: it must be an available " + purpose + " file you uploaded", null);
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Stored store(UUID tenantId, FilePurpose purpose, String contentType, byte[] content, UUID createdBy) {
        if (!purpose.allows(contentType)) {
            throw new IllegalArgumentException("Content type " + contentType + " is not allowed for " + purpose);
        }
        if (content.length < 1 || content.length > purpose.maxBytes()) {
            throw new IllegalArgumentException(
                    "A " + purpose + " file must be between 1 and " + purpose.maxBytes() + " bytes");
        }
        try {
            Verdict verdict = scanner.scan(() -> new ByteArrayInputStream(content), contentType);
            if (!verdict.clean() || !contentType.equals(verdict.sniffedType())) {
                throw new IllegalArgumentException("The content is not a " + contentType + " file");
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("The content could not be scanned", exception);
        }
        tenantSql.setTenant(tenantId);
        UUID id = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        String sha256 = sha256(content);
        jdbc.update("""
                INSERT INTO stored_file (tenant_id, id, purpose, declared_type, sniffed_type, size_bytes, sha256,
                    status, retention_class, delete_after, object_key, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'AVAILABLE', ?, ?, ?, ?)
                """, tenantId, id, purpose.name(), contentType, contentType, content.length, sha256,
                purpose.retentionClass().name(), Timestamp.from(Instant.now().plus(UNOWNED)), key, createdBy);
        try {
            storage.put(key, content);
        } catch (IOException exception) {
            throw new UncheckedIOException("File storage could not be written", exception);
        }
        // The bytes land before the row commits, so a rollback must not leave an object no row names.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    try {
                        storage.delete(key);
                    } catch (IOException exception) {
                        throw new UncheckedIOException("A rolled-back file could not be removed", exception);
                    }
                }
            }
        });
        return new Stored(id, sha256, content.length);
    }

    @Override
    @Transactional
    public DownloadGrant grant(UUID tenantId, UUID fileId, OwnerRecord owner) {
        tenantSql.setTenant(tenantId);
        UUID actor = RequestTenantContext.actorIdentity()
                .orElseThrow(() -> new AccessDeniedException("A verified requester is required for a download"));
        member(tenantId, actor);
        StoredFile file = owned(tenantId, fileId, owner)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "File was not found"));
        // The name is built from the purpose and id; the uploader's own file name is never kept.
        String name = file.purpose().name().toLowerCase().replace('_', '-') + "-"
                + file.id().toString().substring(0, 8) + "." + EXTENSIONS.get(file.sniffedType());
        SignedUrl link = storage.downloadUrl(file.objectKey(), file.sniffedType(), name, DOWNLOAD_GRANT);
        accessLog.record(tenantId, actor, AccessLog.Kind.DOWNLOAD, "stored_file", fileId,
                "Download grant for " + file.purpose().name());
        return new DownloadGrant(link.url(), link.expiresAt());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Instant expiresAt(UUID tenantId, UUID fileId, OwnerRecord owner) {
        tenantSql.setTenant(tenantId);
        return owned(tenantId, fileId, owner)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such file for this record"))
                .deleteAfter();
    }

    private Optional<StoredFile> owned(UUID tenantId, UUID fileId, OwnerRecord owner) {
        return jdbc.query(SELECT_FILE + " AND id = ?"
                        + " AND owner_record_type = ? AND owner_record_id = ? AND status = 'AVAILABLE'"
                        + " AND (delete_after IS NULL OR delete_after > now())", StoredFileService::map,
                tenantId, fileId, owner.type(), owner.id()).stream().findFirst();
    }

    private StoredFile own(UUID tenantId, UUID member, UUID fileId, boolean lock) {
        return jdbc.query(lock ? SELECT_OWN + " FOR UPDATE" : SELECT_OWN, StoredFileService::map,
                tenantId, fileId, member).stream().findFirst().orElseThrow(FileProblem::notFound);
    }

    private Optional<StoredFile> find(UUID tenantId, UUID fileId) {
        return jdbc.query(SELECT_FILE + " AND id = ?", StoredFileService::map, tenantId, fileId).stream().findFirst();
    }

    private UUID member(UUID tenantId, UUID userId) {
        return memberships.approvedMembershipOf(tenantId, userId)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private record Scan(String sniffedType, long size, String sha256, String rejection) {}

    private Scan scan(StoredFile file) {
        try {
            long size = storage.size(file.objectKey());
            if (size > file.purpose().maxBytes()) {
                storage.delete(file.objectKey());
                return new Scan(null, size, null, TOO_LARGE);
            }
            Verdict verdict = scanner.scan(() -> storage.open(file.objectKey()), file.declaredType());
            if (!verdict.clean() || !file.purpose().allows(verdict.sniffedType())) {
                // Rejected bytes are removed at once; the row stays as the record of the rejection.
                storage.delete(file.objectKey());
                return new Scan(verdict.sniffedType(), size, null,
                        verdict.clean() ? ContentTypeScanner.TYPE_MISMATCH : verdict.rejection());
            }
            return new Scan(verdict.sniffedType(), size, sha256(file.objectKey()), null);
        } catch (IOException exception) {
            throw new UncheckedIOException("The uploaded file could not be read", exception);
        }
    }

    private long size(StoredFile file) {
        try {
            return storage.size(file.objectKey());
        } catch (IOException exception) {
            throw new UncheckedIOException("File storage could not be read", exception);
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String sha256(UUID key) throws IOException {
        try (InputStream input = new DigestInputStream(storage.open(key), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(((DigestInputStream) input).getMessageDigest().digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static FilePurpose purpose(String name) {
        try {
            return FilePurpose.valueOf(name);
        } catch (IllegalArgumentException | NullPointerException _) {
            throw FileProblem.invalid("purpose must be one of " + java.util.List.of(FilePurpose.values()));
        }
    }

    private static StoredFile map(ResultSet row, int index) throws SQLException {
        Timestamp deleteAfter = row.getTimestamp("delete_after");
        return new StoredFile(row.getObject("id", UUID.class), FilePurpose.valueOf(row.getString("purpose")),
                row.getString("declared_type"), row.getString("sniffed_type"), row.getLong("size_bytes"),
                row.getString("sha256"), FileStatus.valueOf(row.getString("status")),
                row.getString("rejection_reason"), RetentionClass.valueOf(row.getString("retention_class")),
                deleteAfter == null ? null : deleteAfter.toInstant(), row.getObject("object_key", UUID.class),
                row.getObject("created_by", UUID.class), row.getTimestamp("created_at").toInstant());
    }
}
