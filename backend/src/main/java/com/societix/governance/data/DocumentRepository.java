package com.societix.governance.data;

import com.societix.governance.domain.DocumentFolder;
import com.societix.governance.domain.DocumentKind;
import com.societix.governance.domain.DocumentVersion;
import com.societix.governance.domain.FolderVisibility;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Society document folders, documents and their versions (SOC-165). Callers bind the society first. */
@Repository
public class DocumentRepository {

    /** A document row with its folder's visibility; versions are read separately. */
    public record DocumentRow(
            UUID id,
            UUID folderId,
            FolderVisibility visibility,
            DocumentKind kind,
            String title,
            long version,
            UUID createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    private static final String FOLDER = "SELECT id, name, visibility, created_by, created_at FROM society_document_folder";
    private static final String DOCUMENT = """
            SELECT d.id, d.folder_id, f.visibility, d.kind, d.title, d.version, d.created_by, d.created_at, d.updated_at
            FROM society_document d
            JOIN society_document_folder f ON f.tenant_id = d.tenant_id AND f.id = d.folder_id
            """;
    private static final String VERSION = """
            SELECT id, document_id, version_number, file_id, effective_from, note, published_by, published_at,
                   superseded_by, superseded_at
            FROM society_document_version
            """;

    private final JdbcTemplate jdbc;

    public DocumentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts the folder; false when the society already has a folder of that name (any case). */
    public boolean insertFolder(UUID tenantId, UUID id, String name, FolderVisibility visibility, UUID createdBy) {
        return jdbc.update("""
                INSERT INTO society_document_folder (tenant_id, id, name, visibility, created_by)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, tenantId, id, name, visibility.name(), createdBy) == 1;
    }

    public Optional<DocumentFolder> folder(UUID tenantId, UUID id) {
        return jdbc.query(FOLDER + " WHERE tenant_id = ? AND id = ?", DocumentRepository::folder, tenantId, id)
                .stream().findFirst();
    }

    /** The society's folder with this name, compared without case (SOC-168). */
    public Optional<DocumentFolder> folderNamed(UUID tenantId, String name) {
        return jdbc.query(FOLDER + " WHERE tenant_id = ? AND lower(name) = lower(?)", DocumentRepository::folder,
                tenantId, name).stream().findFirst();
    }

    /** Up to {@code limit} readable folders after ({@code afterName}, {@code afterId}), by name. */
    public List<DocumentFolder> folders(
            UUID tenantId, Set<FolderVisibility> readable, String afterName, UUID afterId, int limit) {
        List<Object> arguments = new ArrayList<>();
        StringBuilder sql = new StringBuilder(FOLDER).append(" WHERE tenant_id = ? AND visibility IN (")
                .append(placeholders(readable)).append(")");
        arguments.add(tenantId);
        readable.forEach(visibility -> arguments.add(visibility.name()));
        if (afterId != null) {
            sql.append(" AND (lower(name), id) > (lower(?), ?)");
            arguments.add(afterName);
            arguments.add(afterId);
        }
        sql.append(" ORDER BY lower(name), id LIMIT ?");
        arguments.add(limit);
        return jdbc.query(sql.toString(), DocumentRepository::folder, arguments.toArray());
    }

    public void insertDocument(UUID tenantId, UUID id, UUID folderId, DocumentKind kind, String title, UUID createdBy) {
        jdbc.update("""
                INSERT INTO society_document (tenant_id, id, folder_id, kind, title, created_by)
                VALUES (?, ?, ?, ?, ?, ?)
                """, tenantId, id, folderId, kind.name(), title, createdBy);
    }

    /** The document, locked for a new version when {@code lock} is set. */
    public Optional<DocumentRow> document(UUID tenantId, UUID id, boolean lock) {
        return jdbc.query(DOCUMENT + " WHERE d.tenant_id = ? AND d.id = ?" + (lock ? " FOR UPDATE OF d" : ""),
                DocumentRepository::document, tenantId, id).stream().findFirst();
    }

    /** Up to {@code limit} readable documents after ({@code afterCreatedAt}, {@code afterId}), newest first. */
    public List<DocumentRow> documents(
            UUID tenantId,
            Set<FolderVisibility> readable,
            UUID folderId,
            DocumentKind kind,
            Instant afterCreatedAt,
            UUID afterId,
            int limit) {
        List<Object> arguments = new ArrayList<>();
        StringBuilder sql = new StringBuilder(DOCUMENT).append(" WHERE d.tenant_id = ? AND f.visibility IN (")
                .append(placeholders(readable)).append(")");
        arguments.add(tenantId);
        readable.forEach(visibility -> arguments.add(visibility.name()));
        if (folderId != null) {
            sql.append(" AND d.folder_id = ?");
            arguments.add(folderId);
        }
        if (kind != null) {
            sql.append(" AND d.kind = ?");
            arguments.add(kind.name());
        }
        if (afterId != null) {
            sql.append(" AND (d.created_at, d.id) < (?, ?)");
            arguments.add(Timestamp.from(afterCreatedAt));
            arguments.add(afterId);
        }
        sql.append(" ORDER BY d.created_at DESC, d.id DESC LIMIT ?");
        arguments.add(limit);
        return jdbc.query(sql.toString(), DocumentRepository::document, arguments.toArray());
    }

    /**
     * Inserts the next version. The database numbers check, the previous version's
     * {@code superseded_by} and the document's version are all set by V53's triggers.
     */
    public void insertVersion(
            UUID tenantId, UUID id, UUID documentId, long number, UUID fileId, LocalDate effectiveFrom, String note,
            UUID publishedBy) {
        jdbc.update("""
                INSERT INTO society_document_version
                    (tenant_id, id, document_id, version_number, file_id, effective_from, note, published_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, id, documentId, number, fileId, effectiveFrom, note, publishedBy);
    }

    /** Every version of each document, oldest first. */
    public Map<UUID, List<DocumentVersion>> versions(UUID tenantId, Collection<UUID> documentIds) {
        if (documentIds.isEmpty()) {
            return Map.of();
        }
        List<Object> arguments = new ArrayList<>();
        arguments.add(tenantId);
        arguments.addAll(documentIds);
        return jdbc.query(VERSION + " WHERE tenant_id = ? AND document_id IN ("
                                + String.join(", ", Collections.nCopies(documentIds.size(), "?"))
                                + ") ORDER BY document_id, version_number",
                        DocumentRepository::version, arguments.toArray())
                .stream()
                .collect(Collectors.groupingBy(DocumentVersion::documentId, Collectors.toList()));
    }

    private static String placeholders(Set<FolderVisibility> readable) {
        // An empty set still needs valid SQL; NULL matches no folder.
        return readable.isEmpty() ? "NULL" : String.join(", ", Collections.nCopies(readable.size(), "?"));
    }

    private static DocumentFolder folder(ResultSet row, int index) throws SQLException {
        return new DocumentFolder(
                row.getObject("id", UUID.class),
                row.getString("name"),
                FolderVisibility.valueOf(row.getString("visibility")),
                row.getObject("created_by", UUID.class),
                row.getTimestamp("created_at").toInstant());
    }

    private static DocumentRow document(ResultSet row, int index) throws SQLException {
        return new DocumentRow(
                row.getObject("id", UUID.class),
                row.getObject("folder_id", UUID.class),
                FolderVisibility.valueOf(row.getString("visibility")),
                DocumentKind.valueOf(row.getString("kind")),
                row.getString("title"),
                row.getLong("version"),
                row.getObject("created_by", UUID.class),
                row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("updated_at").toInstant());
    }

    private static DocumentVersion version(ResultSet row, int index) throws SQLException {
        Timestamp supersededAt = row.getTimestamp("superseded_at");
        return new DocumentVersion(
                row.getObject("id", UUID.class),
                row.getObject("document_id", UUID.class),
                row.getLong("version_number"),
                row.getObject("file_id", UUID.class),
                row.getObject("effective_from", LocalDate.class),
                row.getString("note"),
                row.getObject("published_by", UUID.class),
                row.getTimestamp("published_at").toInstant(),
                row.getObject("superseded_by", UUID.class),
                supersededAt == null ? null : supersededAt.toInstant());
    }
}
