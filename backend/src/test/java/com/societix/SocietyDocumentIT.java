package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-165 society document repository: folders, visibility, versions, downloads and events. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SocietyDocumentIT {

    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);
    private static final LocalDate LONG_AGO = LocalDate.of(2020, 1, 1);

    private enum Visibility { ALL_MEMBERS, OWNERS, COMMITTEE, AUDITOR }

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final TransactionTemplate ownerTransactions;

    @Autowired
    SocietyDocumentIT(
            MockMvc mockMvc,
            com.societix.platform.society.internal.SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Flyway flyway) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        // The migration owner, to exercise V53's triggers below the runtime role's grants.
        this.owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.ownerTransactions = new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource()));
    }

    // Acceptance: folder visibility is enforced for every role.
    @Test
    void everyRoleReadsExactlyTheFoldersItsVisibilityAllows() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        Map<Visibility, UUID> documents = new EnumMap<>(Visibility.class);
        for (Visibility visibility : Visibility.values()) {
            UUID folder = folder(secretary, visibility.name() + " folder", visibility);
            documents.put(visibility, document(treasurer, folder, "POLICY", visibility + " policy", null));
        }

        Map<String, Set<Visibility>> expected = new LinkedHashMap<>();
        expected.put("SECRETARY", Set.of(Visibility.values()));
        expected.put("TREASURER", Set.of(Visibility.values()));
        expected.put("COMMITTEE_MEMBER", Set.of(Visibility.values()));
        expected.put("AUDITOR", Set.of(Visibility.ALL_MEMBERS, Visibility.OWNERS, Visibility.AUDITOR));
        expected.put("OWNER", Set.of(Visibility.ALL_MEMBERS, Visibility.OWNERS));
        expected.put("TENANT", Set.of(Visibility.ALL_MEMBERS));
        for (var entry : expected.entrySet()) {
            Member reader = fixtures.member(tenant, entry.getKey());
            JsonNode listed = read(perform(get("/api/v1/documents"), reader).andExpect(status().isOk()));
            Set<String> listedIds = new java.util.HashSet<>();
            listed.get("items").forEach(item -> listedIds.add(item.get("id").asString()));
            assertThat(listedIds).as("documents listed for %s", entry.getKey()).containsExactlyInAnyOrderElementsOf(
                    entry.getValue().stream().map(v -> documents.get(v).toString()).toList());
            assertThat(listed.get("nextCursor").isNull()).isTrue();
            JsonNode folders = read(perform(get("/api/v1/document-folders"), reader).andExpect(status().isOk()));
            assertThat(folders.get("items")).as("folders listed for %s", entry.getKey()).hasSize(entry.getValue().size());
            for (Visibility visibility : Visibility.values()) {
                boolean allowed = entry.getValue().contains(visibility);
                UUID document = documents.get(visibility);
                perform(get("/api/v1/documents/{id}", document), reader)
                        .andExpect(status().is(allowed ? 200 : 404));
                perform(get("/api/v1/documents/{id}/versions/1", document), reader)
                        .andExpect(status().is(allowed ? 200 : 404));
                perform(get("/api/v1/documents/{id}/download", document), reader)
                        .andExpect(status().is(allowed ? 200 : 404));
            }
        }

        // Guards and staff read no folder at all, so they are refused outright.
        List<Member> outsiders = List.of(
                fixtures.memberOfType(tenant, "SECURITY_GUARD", "GUARD"),
                fixtures.memberOfType(tenant, "STAFF", "FACILITY_MANAGER"),
                fixtures.memberOfType(tenant, "STAFF", "ACCOUNTANT"));
        for (Member outsider : outsiders) {
            perform(get("/api/v1/documents"), outsider).andExpect(status().isForbidden());
            perform(get("/api/v1/document-folders"), outsider).andExpect(status().isForbidden());
            perform(get("/api/v1/documents/{id}", documents.get(Visibility.ALL_MEMBERS)), outsider)
                    .andExpect(status().isForbidden());
            perform(get("/api/v1/documents/{id}/download", documents.get(Visibility.ALL_MEMBERS)), outsider)
                    .andExpect(status().isForbidden());
        }

        // Only the secretary creates folders; only the committee publishes.
        Member tenantMember = fixtures.member(tenant, "TENANT");
        Member auditor = fixtures.member(tenant, "AUDITOR");
        UUID folder = folder(secretary, "Committee minutes", Visibility.COMMITTEE);
        createFolder(treasurer, "Treasurer folder", Visibility.ALL_MEMBERS, "f-" + UUID.randomUUID())
                .andExpect(status().isForbidden());
        createFolder(secretary, "committee MINUTES", Visibility.ALL_MEMBERS, "f-" + UUID.randomUUID())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        for (Member reader : List.of(tenantMember, auditor, fixtures.member(tenant, "OWNER"))) {
            createDocument(reader, folder, "MINUTES", "Minutes", UUID.randomUUID(), null, "d-" + UUID.randomUUID())
                    .andExpect(status().isForbidden());
        }
        assertThat(fixtures.count(tenant, "society_document", "true")).isEqualTo(4);
    }

    // Acceptance: a bylaw carries effective_from and superseded_by, and publishing or superseding emits
    // an event SOC-180 consumes. Acceptance: the download returns a short-lived grant and is logged.
    @Test
    void bylawVersionsTakeEffectInOrderSupersedeTheirPredecessorAndEmitEvents() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        Member owner = fixtures.member(tenant, "OWNER");
        UUID folder = folder(secretary, "Bylaws", Visibility.ALL_MEMBERS);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        LocalDate next = today.plusDays(30);

        // A bylaw must say when it takes effect.
        createDocument(secretary, folder, "BYLAW", "Model bylaws", available(secretary), null, "no-date")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        UUID document = document(secretary, folder, "BYLAW", "Model bylaws", LONG_AGO);
        JsonNode first = read(perform(get("/api/v1/documents/{id}", document), owner).andExpect(status().isOk()));
        assertThat(first.get("version").asLong()).isEqualTo(1);
        assertThat(first.get("inForce").get("version").asLong()).isEqualTo(1);
        assertThat(first.get("inForce").get("effectiveFrom").asString()).isEqualTo(LONG_AGO.toString());
        assertThat(first.get("inForce").get("supersededBy").isNull()).isTrue();
        JsonNode firstEvent = event(tenant, "governance.document.published", document, 1);
        assertThat(firstEvent.get("kind").asString()).isEqualTo("BYLAW");
        assertThat(firstEvent.get("visibility").asString()).isEqualTo("ALL_MEMBERS");
        assertThat(firstEvent.get("effectiveFrom").asString()).isEqualTo(LONG_AGO.toString());
        assertThat(firstEvent.get("supersedesVersion").isNull()).isTrue();
        assertThat(firstEvent.toString()).doesNotContain("Model bylaws");

        // A new version cannot take effect before the one it supersedes, or be based on an old version.
        publish(secretary, document, 1, available(secretary), LONG_AGO.minusDays(1), "early")
                .andExpect(status().isBadRequest());
        publish(secretary, document, 1, available(secretary), null, "undated").andExpect(status().isBadRequest());
        String amendment = "amend-" + UUID.randomUUID();
        JsonNode second = read(publish(secretary, document, 1, available(secretary), next, amendment)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/documents/" + document + "/versions/2"))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.status").value("UPCOMING"))
                .andExpect(jsonPath("$.effectiveFrom").value(next.toString())));
        publish(secretary, document, 1, available(secretary), next, "stale-" + UUID.randomUUID())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        assertThat(fixtures.count(tenant, "society_document_version", "document_id = ?", document)).isEqualTo(2);

        JsonNode detail = read(perform(get("/api/v1/documents/{id}", document), owner).andExpect(status().isOk()));
        assertThat(detail.get("version").asLong()).isEqualTo(2);
        JsonNode v1 = detail.get("versions").get(0);
        assertThat(v1.get("status").asString()).isEqualTo("IN_FORCE");
        assertThat(v1.get("supersededBy").asString()).isEqualTo(second.get("id").asString());
        assertThat(v1.get("supersededByVersion").asLong()).isEqualTo(2);
        assertThat(v1.get("effectiveUntil").asString()).isEqualTo(next.toString());
        assertThat(v1.get("supersededAt").isNull()).isFalse();
        assertThat(detail.get("inForce").get("version").asLong()).isEqualTo(1);
        assertThat(detail.get("latest").get("version").asLong()).isEqualTo(2);

        JsonNode published = event(tenant, "governance.document.published", document, 2);
        assertThat(published.get("supersedesVersion").asLong()).isEqualTo(1);
        assertThat(published.get("supersedesVersionId").asString()).isEqualTo(v1.get("id").asString());
        assertThat(published.get("effectiveFrom").asString()).isEqualTo(next.toString());
        JsonNode superseded = event(tenant, "governance.document.superseded", document, 1);
        assertThat(superseded.get("supersededByVersion").asLong()).isEqualTo(2);
        assertThat(superseded.get("effectiveUntil").asString()).isEqualTo(next.toString());
        assertThat(fixtures.count(tenant, "outbox", "event_type like 'governance.document.%'")).isEqualTo(3);

        // The default download is the version in force today; each grant is short-lived and logged.
        JsonNode grant = read(perform(get("/api/v1/documents/{id}/download", document), owner)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.version").value(1)));
        assertThat(Instant.parse(grant.get("expiresAt").asString()))
                .isBetween(Instant.now().plus(Duration.ofMinutes(4)), Instant.now().plus(Duration.ofMinutes(6)));
        mockMvc.perform(get(URI.create(grant.get("url").asString()))).andExpect(status().isOk());
        perform(get("/api/v1/documents/{id}/download?version=2", document), owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));
        perform(get("/api/v1/documents/{id}/download?version=3", document), owner).andExpect(status().isNotFound());
        perform(get("/api/v1/documents/{id}/download?version=0", document), owner).andExpect(status().isBadRequest());
        assertThat(fixtures.count(tenant, "access_log",
                "kind = 'DOWNLOAD' and actor_identity_id = ? and actor_membership_id = ? and subject_type = 'stored_file' "
                        + "and subject_id = ?::uuid",
                owner.userId(), owner.membershipId(), v1.get("fileId").asString())).isOne();
        assertThat(fixtures.count(tenant, "access_log",
                "kind = 'DOWNLOAD' and subject_id = ?::uuid", second.get("fileId").asString())).isOne();
        assertThat(fixtures.count(tenant, "access_log", "kind = 'DOWNLOAD'")).isEqualTo(2);
    }

    // Acceptance: POST /documents and POST /documents/{id}/versions take an Idempotency-Key.
    @Test
    void repeatedCommandsWithTheSameKeyAreReplayedNotRepeated() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        String folderKey = "folder-" + UUID.randomUUID();
        String firstFolder = read(createFolder(secretary, "Registration", Visibility.OWNERS, folderKey)
                .andExpect(status().isCreated())).get("id").asString();
        createFolder(secretary, "Registration", Visibility.OWNERS, folderKey)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(firstFolder));
        UUID folder = UUID.fromString(firstFolder);

        UUID file = available(secretary);
        String key = "doc-" + UUID.randomUUID();
        String created = read(createDocument(secretary, folder, "REGISTRATION", "Registration certificate", file, null, key)
                .andExpect(status().isCreated())).get("id").asString();
        createDocument(secretary, folder, "REGISTRATION", "Registration certificate", file, null, key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", "/api/v1/documents/" + created))
                .andExpect(jsonPath("$.id").value(created));
        createDocument(secretary, folder, "REGISTRATION", "Another title", file, null, key)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        UUID document = UUID.fromString(created);

        UUID amended = available(secretary);
        String versionKey = "ver-" + UUID.randomUUID();
        publish(secretary, document, 1, amended, null, versionKey).andExpect(status().isCreated());
        publish(secretary, document, 1, amended, null, versionKey)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.version").value(2));
        assertThat(fixtures.count(tenant, "society_document", "true")).isOne();
        assertThat(fixtures.count(tenant, "society_document_version", "true")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "outbox", "event_type = 'governance.document.published'")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "outbox", "event_type = 'governance.document.superseded'")).isOne();

        // A file belongs to one version, and only its uploader can publish it.
        publish(secretary, document, 2, amended, null, "reuse-" + UUID.randomUUID()).andExpect(status().isBadRequest());
        Member treasurer = fixtures.member(tenant, "OWNER", "TREASURER");
        publish(treasurer, document, 2, available(secretary), null, "theirs-" + UUID.randomUUID())
                .andExpect(status().isBadRequest());
        publish(treasurer, document, 2, UUID.randomUUID(), null, "missing-" + UUID.randomUUID())
                .andExpect(status().isBadRequest());
        createDocument(secretary, folder, "POLICY", " ", available(secretary), null, "blank-" + UUID.randomUUID())
                .andExpect(status().isBadRequest());
        publish(secretary, document, 2, available(secretary), null, null).andExpect(status().isBadRequest());
        assertThat(fixtures.count(tenant, "society_document_version", "true")).isEqualTo(2);
    }

    // Acceptance: the endpoints are tenant-isolated.
    @Test
    void anotherSocietyCannotSeeUseOrChangeTheDocuments() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member secretaryA = fixtures.member(tenantA, "OWNER", "SECRETARY");
        Member secretaryB = fixtures.member(tenantB, "OWNER", "SECRETARY");
        UUID folderA = folder(secretaryA, "Bylaws", Visibility.ALL_MEMBERS);
        UUID document = document(secretaryA, folderA, "BYLAW", "Bylaws of A", LONG_AGO);
        folder(secretaryB, "Bylaws", Visibility.ALL_MEMBERS);

        perform(get("/api/v1/documents/{id}", document), secretaryB).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));
        perform(get("/api/v1/documents/{id}/download", document), secretaryB).andExpect(status().isNotFound());
        perform(get("/api/v1/document-folders/{id}", folderA), secretaryB).andExpect(status().isNotFound());
        assertThat(read(perform(get("/api/v1/documents"), secretaryB)).get("items")).isEmpty();
        assertThat(read(perform(get("/api/v1/documents?folderId=" + folderA), secretaryB)).get("items")).isEmpty();
        assertThat(read(perform(get("/api/v1/document-folders"), secretaryB)).get("items")).hasSize(1);
        publish(secretaryB, document, 1, available(secretaryB), LONG_AGO, "b-" + UUID.randomUUID())
                .andExpect(status().isNotFound());
        createDocument(secretaryB, folderA, "POLICY", "Into A", available(secretaryB), null, "b-" + UUID.randomUUID())
                .andExpect(status().isNotFound());
        // A's own file cannot be published into B, even by id.
        UUID fileA = available(secretaryA);
        UUID folderB = UUID.fromString(read(perform(get("/api/v1/document-folders"), secretaryB))
                .get("items").get(0).get("id").asString());
        createDocument(secretaryB, folderB, "POLICY", "Stolen", fileA, null, "b-" + UUID.randomUUID())
                .andExpect(status().isBadRequest());

        assertThat(fixtures.count(tenantB, "society_document", "true")).isZero();
        for (String table : List.of("society_document_folder", "society_document", "society_document_version")) {
            assertThat(fixtures.count(tenantB, table, "tenant_id = ?", tenantA)).as(table).isZero();
            assertThat(fixtures.count(null, table, "true")).as(table + " with no society bound").isZero();
            assertThat(fixtures.count(tenantA, table, "true")).as(table).isPositive();
        }
        assertThat(fixtures.count(tenantB, "outbox", "event_type like 'governance.document.%'")).isZero();
        assertThat(fixtures.count(tenantB, "access_log", "kind = 'DOWNLOAD'")).isZero();
        // Under tenant B, the runtime role cannot write rows into society A.
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                        "insert into society_document_folder (tenant_id, id, name, visibility, created_by) "
                                + "values (?, ?, 'x', 'ALL_MEMBERS', ?)",
                        tenantA, UUID.randomUUID(), secretaryA.membershipId())))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void listsPageWithOpaqueCursorsAndFilterByFolderAndKind() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID minutes = folder(secretary, "Minutes", Visibility.ALL_MEMBERS);
        UUID policies = folder(secretary, "Policies", Visibility.ALL_MEMBERS);
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            created.add(document(secretary, minutes, "MINUTES", "AGM " + i, null).toString());
        }
        document(secretary, policies, "POLICY", "Pets", null);

        JsonNode page = read(perform(get("/api/v1/documents?limit=2&folderId=" + minutes), secretary));
        assertThat(page.get("items")).hasSize(2);
        String cursor = page.get("nextCursor").asString();
        JsonNode rest = read(perform(get("/api/v1/documents?limit=2&folderId=" + minutes + "&cursor=" + cursor), secretary));
        assertThat(rest.get("items")).hasSize(1);
        assertThat(rest.get("nextCursor").isNull()).isTrue();
        List<String> listed = new ArrayList<>();
        page.get("items").forEach(item -> listed.add(item.get("id").asString()));
        rest.get("items").forEach(item -> listed.add(item.get("id").asString()));
        assertThat(listed).containsExactlyElementsOf(created.reversed());
        assertThat(page.get("items").get(0).get("versions").isNull()).isTrue();
        assertThat(page.get("items").get(0).get("inForce").get("version").asLong()).isEqualTo(1);

        assertThat(read(perform(get("/api/v1/documents?kind=POLICY"), secretary)).get("items")).hasSize(1);
        perform(get("/api/v1/documents?cursor=not-a-cursor"), secretary)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        perform(get("/api/v1/documents?limit=101"), secretary).andExpect(status().isBadRequest());
        JsonNode folders = read(perform(get("/api/v1/document-folders?limit=1"), secretary));
        assertThat(folders.get("items").get(0).get("name").asString()).isEqualTo("Minutes");
        JsonNode moreFolders = read(perform(
                get("/api/v1/document-folders?limit=1&cursor=" + folders.get("nextCursor").asString()), secretary));
        assertThat(moreFolders.get("items").get(0).get("name").asString()).isEqualTo("Policies");
        assertThat(moreFolders.get("nextCursor").isNull()).isTrue();
    }

    // Versions are append-only and the database keeps every document rule, whoever writes.
    @Test
    void theDatabaseKeepsDocumentsVersionsAndFoldersAppendOnly() throws Exception {
        UUID tenant = fixtures.society();
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID folder = folder(secretary, "Bylaws", Visibility.ALL_MEMBERS);
        UUID document = document(secretary, folder, "BYLAW", "Bylaws", LONG_AGO);
        publish(secretary, document, 1, available(secretary), LONG_AGO.plusYears(1), "v2-" + UUID.randomUUID())
                .andExpect(status().isCreated());
        Map<String, Object> v1 = owner.queryForMap(
                "select * from society_document_version where tenant_id = ? and document_id = ? and version_number = 1",
                tenant, document);
        Map<String, Object> v2 = owner.queryForMap(
                "select * from society_document_version where tenant_id = ? and document_id = ? and version_number = 2",
                tenant, document);
        UUID v1Id = (UUID) v1.get("id");

        // The runtime role has no grant to rewrite or remove anything.
        for (String sql : List.of(
                "update society_document set title = 'Changed'",
                "update society_document_version set effective_from = date '2019-01-01'",
                "delete from society_document_version",
                "delete from society_document",
                "update society_document_folder set visibility = 'COMMITTEE'",
                "delete from society_document_folder")) {
            assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(sql)))
                    .as(sql).isInstanceOf(DataAccessException.class).hasStackTraceContaining("permission denied");
        }

        // Even the migration owner cannot break the rules the triggers keep.
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("update society_document_version set effective_from = date '2019-01-01' where id = '" + v1Id + "'",
                "superseded document version cannot change");
        refused.put("update society_document_version set note = 'x' where id = '" + v2.get("id") + "'",
                "published document version cannot change");
        refused.put("update society_document_version set superseded_by = '" + v1Id + "', superseded_at = now() "
                + "where id = '" + v2.get("id") + "'", "superseded only by the next version");
        refused.put("delete from society_document_version where id = '" + v1Id + "'", "cannot be changed or removed");
        refused.put("truncate society_document_version cascade", "cannot be changed or removed");
        refused.put("delete from society_document where id = '" + document + "'", "cannot be changed or removed");
        refused.put("update society_document set title = 'Changed' where id = '" + document + "'",
                "keeps its folder, kind and title");
        refused.put("update society_document set updated_at = now() where id = '" + document + "'",
                "changes only when a version is published");
        refused.put("update society_document_folder set name = 'Renamed' where id = '" + folder + "'", "cannot be changed or removed");
        refused.put("insert into society_document_version (tenant_id, id, document_id, version_number, file_id, "
                + "effective_from, published_by) values ('" + tenant + "', gen_random_uuid(), '" + document + "', 5, '"
                + available(secretary) + "', date '2030-01-01', '" + secretary.membershipId() + "')",
                "must follow the newest version");
        refused.put("insert into society_document_version (tenant_id, id, document_id, version_number, file_id, "
                + "effective_from, published_by) values ('" + tenant + "', gen_random_uuid(), '" + document + "', 3, '"
                + available(secretary) + "', date '2020-06-01', '" + secretary.membershipId() + "')",
                "cannot take effect before");
        refused.put("insert into society_document (tenant_id, id, folder_id, kind, title, version, created_by) values ('"
                + tenant + "', gen_random_uuid(), '" + folder + "', 'POLICY', 'Versioned', 3, '"
                + secretary.membershipId() + "')", "starts at version 0");
        refused.put("insert into society_document (tenant_id, id, folder_id, kind, title, created_by) values ('"
                + tenant + "', gen_random_uuid(), '" + folder + "', 'POLICY', 'Empty', '"
                + secretary.membershipId() + "')", "needs at least one version");
        for (var entry : refused.entrySet()) {
            assertThatThrownBy(() -> ownerTransactions.executeWithoutResult(status -> owner.execute(entry.getKey())))
                    .as(entry.getKey()).hasStackTraceContaining(entry.getValue());
        }
        assertThat(owner.queryForObject("select version from society_document where id = ?", Long.class, document))
                .isEqualTo(2);
        assertThat(owner.queryForObject("select count(*) from society_document_version where document_id = ?",
                Long.class, document)).isEqualTo(2);
    }

    private UUID folder(Member secretary, String name, Visibility visibility) throws Exception {
        return UUID.fromString(read(createFolder(secretary, name, visibility, "folder-" + UUID.randomUUID())
                .andExpect(status().isCreated())).get("id").asString());
    }

    private ResultActions createFolder(Member member, String name, Visibility visibility, String key) throws Exception {
        return perform(post("/api/v1/document-folders").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("name", name, "visibility", visibility.name()))), member);
    }

    private UUID document(Member member, UUID folder, String kind, String title, LocalDate effectiveFrom)
            throws Exception {
        return UUID.fromString(read(createDocument(member, folder, kind, title, available(member), effectiveFrom,
                        "doc-" + UUID.randomUUID())
                .andExpect(status().isCreated())).get("id").asString());
    }

    private ResultActions createDocument(
            Member member, UUID folder, String kind, String title, UUID fileId, LocalDate effectiveFrom, String key)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("folderId", folder.toString());
        body.put("kind", kind);
        body.put("title", title);
        body.put("fileId", fileId.toString());
        if (effectiveFrom != null) {
            body.put("effectiveFrom", effectiveFrom.toString());
        }
        return perform(post("/api/v1/documents").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(body)), member);
    }

    private ResultActions publish(
            Member member, UUID document, long expectedVersion, UUID fileId, LocalDate effectiveFrom, String key)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("expectedVersion", expectedVersion);
        body.put("fileId", fileId.toString());
        if (effectiveFrom != null) {
            body.put("effectiveFrom", effectiveFrom.toString());
        }
        MockHttpServletRequestBuilder request = post("/api/v1/documents/{id}/versions", document)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(body));
        return perform(key == null ? request : request.header("Idempotency-Key", key), member);
    }

    /** An available DOCUMENT upload of the member's. */
    private UUID available(Member member) throws Exception {
        JsonNode begun = read(perform(post("/api/v1/uploads").contentType(MediaType.APPLICATION_JSON)
                        .content(fixtures.json(Map.of(
                                "purpose", "DOCUMENT", "contentType", "application/pdf", "size", PDF.length))), member)
                .andExpect(status().isCreated()));
        mockMvc.perform(put(URI.create(begun.get("upload").get("url").asString()))
                        .contentType(MediaType.APPLICATION_PDF).content(PDF))
                .andExpect(status().isNoContent());
        UUID fileId = UUID.fromString(begun.get("fileId").asString());
        perform(post("/api/v1/uploads/{id}/complete", fileId), member)
                .andExpect(jsonPath("$.status").value("AVAILABLE"));
        return fileId;
    }

    private JsonNode event(UUID tenant, String type, UUID document, long version) {
        Supplier<List<String>> payloads = () -> jdbcTemplate.queryForList(
                "select payload::text from outbox where event_type = ? and payload->>'documentId' = ? "
                        + "and (payload->>'version')::bigint = ?",
                String.class, type, document.toString(), version);
        List<String> found = fixtures.inTenant(tenant, payloads);
        assertThat(found).as("%s for version %s", type, version).hasSize(1);
        return fixtures.read(found.getFirst());
    }

    private JsonNode read(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }
}
