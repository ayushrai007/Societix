package com.societix.governance.internal;

import com.societix.governance.data.DocumentRepository;
import com.societix.governance.data.DocumentRepository.DocumentRow;
import com.societix.governance.domain.DocumentFolder;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.DocumentVersion;
import com.societix.governance.domain.FolderVisibility;
import com.societix.governance.domain.SocietyDocument;
import com.societix.platform.BadRequestException;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.files.StoredFiles.DownloadGrant;
import com.societix.platform.files.StoredFiles.OwnerRecord;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The society document repository (SOC-165). Folders decide who reads; every document keeps all its
 * versions, each in force from its effective date until the next one's. Publishing a version writes
 * {@value #PUBLISHED} and, for the version it supersedes, {@value #SUPERSEDED} in the same transaction,
 * for the knowledge index (SOC-180).
 *
 * <p>A document or folder the caller may not read answers {@code 404}, as if it did not exist.
 */
@Service
public class DocumentService {

    public static final String PUBLISHED = "governance.document.published";
    public static final String SUPERSEDED = "governance.document.superseded";

    /** The owner type of a version's file in {@code stored_file}. */
    static final String FILE_OWNER = "society_document_version";

    private final TenantSql tenantSql;
    private final DocumentRepository documents;
    private final MembershipAccess memberships;
    private final StoredFiles files;
    private final BusinessCalendar calendar;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public DocumentService(
            TenantSql tenantSql,
            DocumentRepository documents,
            MembershipAccess memberships,
            StoredFiles files,
            BusinessCalendar calendar,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.documents = documents;
        this.memberships = memberships;
        this.files = files;
        this.calendar = calendar;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** A downloadable version: the link expires five minutes after it is issued. */
    public record Download(UUID documentId, long version, DownloadGrant grant) {}

    @Transactional
    public DocumentFolder createFolder(UUID tenantId, UUID userId, String name, FolderVisibility visibility) {
        tenantSql.setTenant(tenantId);
        UUID creator = membership(tenantId, userId);
        UUID id = UUID.randomUUID();
        if (!documents.insertFolder(tenantId, id, name.strip(), visibility, creator)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The society already has a folder with this name");
        }
        return documents.folder(tenantId, id).orElseThrow();
    }

    /**
     * The society's folder named {@code name} (compared without case), created with {@code visibility}
     * when it has none (SOC-168). An existing folder keeps the visibility the Secretary gave it.
     */
    @Transactional
    DocumentFolder folderNamed(UUID tenantId, UUID creatorMembershipId, String name, FolderVisibility visibility) {
        tenantSql.setTenant(tenantId);
        return documents.folderNamed(tenantId, name).orElseGet(() -> {
            documents.insertFolder(tenantId, UUID.randomUUID(), name, visibility, creatorMembershipId);
            return documents.folderNamed(tenantId, name).orElseThrow();
        });
    }

    @Transactional(readOnly = true)
    public DocumentFolder folder(UUID tenantId, Set<FolderVisibility> readable, UUID folderId) {
        tenantSql.setTenant(tenantId);
        return documents.folder(tenantId, folderId)
                .filter(folder -> readable.contains(folder.visibility()))
                .orElseThrow(DocumentService::folderNotFound);
    }

    @Transactional(readOnly = true)
    public CursorPage<DocumentFolder> folders(UUID tenantId, Set<FolderVisibility> readable, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        String key = Cursors.decode(cursor);
        String afterName = null;
        UUID afterId = null;
        if (key != null) {
            int split = key.lastIndexOf('|');
            if (split < 1) {
                throw Cursors.invalidCursor();
            }
            afterName = key.substring(0, split);
            afterId = uuid(key.substring(split + 1));
        }
        return CursorPage.of(documents.folders(tenantId, readable, afterName, afterId, limit + 1), limit,
                folder -> folder.name() + "|" + folder.id());
    }

    /** Creates a document with its first version, which owns {@code fileId} from now on. */
    @Transactional
    public SocietyDocument create(
            UUID tenantId,
            UUID userId,
            UUID folderId,
            DocumentKind kind,
            String title,
            UUID fileId,
            LocalDate effectiveFrom,
            String note) {
        tenantSql.setTenant(tenantId);
        UUID publisher = membership(tenantId, userId);
        DocumentFolder folder = documents.folder(tenantId, folderId).orElseThrow(DocumentService::folderNotFound);
        LocalDate today = calendar.today(tenantId);
        LocalDate from = effectiveFrom(kind, effectiveFrom, today);
        UUID documentId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        // Attach first: it refuses a file that is not this member's available DOCUMENT upload in this
        // society, before any row points at it.
        files.attach(tenantId, fileId, FilePurpose.DOCUMENT, new OwnerRecord(FILE_OWNER, versionId), publisher);
        documents.insertDocument(tenantId, documentId, folder.id(), kind, title.strip(), publisher);
        documents.insertVersion(tenantId, versionId, documentId, 1, fileId, from, strip(note), publisher);
        SocietyDocument document = read(tenantId, documentId, today);
        published(tenantId, document, document.version(1).orElseThrow(), null);
        return document;
    }

    /**
     * Publishes the next version of a document. {@code expectedVersion} must be the document's current
     * version; the new version supersedes the newest one and must not take effect before it.
     */
    @Transactional
    public SocietyDocument publishVersion(
            UUID tenantId,
            UUID userId,
            UUID documentId,
            long expectedVersion,
            UUID fileId,
            LocalDate effectiveFrom,
            String note) {
        tenantSql.setTenant(tenantId);
        UUID publisher = membership(tenantId, userId);
        DocumentRow row = documents.document(tenantId, documentId, true).orElseThrow(DocumentService::notFound);
        if (row.version() != expectedVersion) {
            throw new StaleVersionException("document", row.version());
        }
        LocalDate today = calendar.today(tenantId);
        SocietyDocument before = assemble(row, documents.versions(tenantId, List.of(documentId)), today);
        DocumentVersion previous = before.latest().orElseThrow();
        LocalDate from = effectiveFrom(row.kind(), effectiveFrom, today);
        if (from.isBefore(previous.effectiveFrom())) {
            throw new BadRequestException("Validation failed",
                    "effectiveFrom cannot be before " + previous.effectiveFrom()
                            + ", when the version it supersedes takes effect", null);
        }
        UUID versionId = UUID.randomUUID();
        files.attach(tenantId, fileId, FilePurpose.DOCUMENT, new OwnerRecord(FILE_OWNER, versionId), publisher);
        documents.insertVersion(tenantId, versionId, documentId, previous.number() + 1, fileId, from, strip(note), publisher);
        SocietyDocument document = read(tenantId, documentId, today);
        DocumentVersion published = document.version(previous.number() + 1).orElseThrow();
        DocumentVersion superseded = document.version(previous.number()).orElseThrow();
        published(tenantId, document, published, superseded);
        superseded(tenantId, document, superseded, published);
        return document;
    }

    @Transactional(readOnly = true)
    public SocietyDocument get(UUID tenantId, Set<FolderVisibility> readable, UUID documentId) {
        tenantSql.setTenant(tenantId);
        SocietyDocument document = read(tenantId, documentId, calendar.today(tenantId));
        if (!readable.contains(document.visibility())) {
            throw notFound();
        }
        return document;
    }

    @Transactional(readOnly = true)
    public CursorPage<SocietyDocument> list(
            UUID tenantId,
            Set<FolderVisibility> readable,
            UUID folderId,
            DocumentKind kind,
            String cursor,
            int limit) {
        tenantSql.setTenant(tenantId);
        String key = Cursors.decode(cursor);
        Instant afterCreatedAt = null;
        UUID afterId = null;
        if (key != null) {
            int split = key.indexOf('|');
            if (split < 1) {
                throw Cursors.invalidCursor();
            }
            try {
                afterCreatedAt = Instant.parse(key.substring(0, split));
            } catch (DateTimeParseException exception) {
                throw Cursors.invalidCursor();
            }
            afterId = uuid(key.substring(split + 1));
        }
        List<DocumentRow> rows =
                documents.documents(tenantId, readable, folderId, kind, afterCreatedAt, afterId, limit + 1);
        LocalDate today = calendar.today(tenantId);
        Map<UUID, List<DocumentVersion>> versions =
                documents.versions(tenantId, rows.stream().map(DocumentRow::id).toList());
        return CursorPage.of(rows.stream().map(row -> assemble(row, versions, today)).toList(), limit,
                document -> document.createdAt() + "|" + document.id());
    }

    /**
     * Issues a short-lived download link for one version, by default the one in force today (or, when
     * none has taken effect yet, the newest). The grant is recorded in the access log as a
     * {@code DOWNLOAD} of the version's file; a failed log write issues no link.
     */
    @Transactional
    public Download download(UUID tenantId, Set<FolderVisibility> readable, UUID documentId, Long versionNumber) {
        tenantSql.setTenant(tenantId);
        if (versionNumber != null && versionNumber < 1) {
            throw new BadRequestException("Validation failed", "version must be 1 or more", null);
        }
        SocietyDocument document = read(tenantId, documentId, calendar.today(tenantId));
        if (!readable.contains(document.visibility())) {
            throw notFound();
        }
        DocumentVersion version = versionNumber == null
                ? document.inForce().or(document::latest).orElseThrow()
                : document.version(versionNumber).orElseThrow(DocumentService::versionNotFound);
        DownloadGrant grant = files.grant(tenantId, version.fileId(), new OwnerRecord(FILE_OWNER, version.id()));
        return new Download(document.id(), version.number(), grant);
    }

    private SocietyDocument read(UUID tenantId, UUID documentId, LocalDate today) {
        DocumentRow row = documents.document(tenantId, documentId, false).orElseThrow(DocumentService::notFound);
        return assemble(row, documents.versions(tenantId, List.of(documentId)), today);
    }

    private static SocietyDocument assemble(DocumentRow row, Map<UUID, List<DocumentVersion>> versions, LocalDate today) {
        return new SocietyDocument(row.id(), row.folderId(), row.visibility(), row.kind(), row.title(), row.version(),
                row.createdBy(), row.createdAt(), row.updatedAt(), versions.getOrDefault(row.id(), List.of()), today);
    }

    /** {@value #PUBLISHED}: ids, kind, version and dates only; no title, note or file content. */
    private void published(UUID tenantId, SocietyDocument document, DocumentVersion version, DocumentVersion supersedes) {
        ObjectNode payload = base(document, version);
        payload.put("publishedAt", version.publishedAt().toString());
        payload.put("supersedesVersionId", supersedes == null ? null : supersedes.id().toString());
        if (supersedes == null) {
            payload.putNull("supersedesVersion");
        } else {
            payload.put("supersedesVersion", supersedes.number());
        }
        outbox.append(new OutboxEvent(tenantId, PUBLISHED, payload));
    }

    /** {@value #SUPERSEDED}: the version stays in force until {@code effectiveUntil}, its successor's date. */
    private void superseded(UUID tenantId, SocietyDocument document, DocumentVersion version, DocumentVersion by) {
        ObjectNode payload = base(document, version);
        payload.put("effectiveUntil", by.effectiveFrom().toString());
        payload.put("supersededByVersionId", by.id().toString());
        payload.put("supersededByVersion", by.number());
        payload.put("supersededAt", version.supersededAt().toString());
        outbox.append(new OutboxEvent(tenantId, SUPERSEDED, payload));
    }

    private ObjectNode base(SocietyDocument document, DocumentVersion version) {
        ObjectNode payload = jsonMapper.createObjectNode();
        payload.put("documentId", document.id().toString());
        payload.put("folderId", document.folderId().toString());
        payload.put("visibility", document.visibility().name());
        payload.put("kind", document.kind().name());
        payload.put("versionId", version.id().toString());
        payload.put("version", version.number());
        payload.put("effectiveFrom", version.effectiveFrom().toString());
        return payload;
    }

    private static LocalDate effectiveFrom(DocumentKind kind, LocalDate requested, LocalDate today) {
        if (requested != null) {
            return requested;
        }
        if (kind.requiresEffectiveFrom()) {
            throw new BadRequestException("Validation failed", "A " + kind + " version needs effectiveFrom", null);
        }
        return today;
    }

    private UUID membership(UUID tenantId, UUID userId) {
        return memberships.approvedMembershipOf(tenantId, userId)
                .orElseThrow(() -> new AccessDeniedException("An approved society membership is required"));
    }

    private static String strip(String note) {
        return note == null || note.isBlank() ? null : note.strip();
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw Cursors.invalidCursor();
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Document was not found");
    }

    private static ResponseStatusException folderNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Folder was not found");
    }

    private static ResponseStatusException versionNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Document version was not found");
    }
}
