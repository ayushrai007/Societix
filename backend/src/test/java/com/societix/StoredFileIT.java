package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.BadRequestException;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.files.StoredFiles.DownloadGrant;
import com.societix.platform.files.StoredFiles.OwnerRecord;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.society.internal.SocietyOnboardingService;
import com.societix.platform.tenancy.RequestTenantContext;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-52 private files: upload, scan, attach, download grants, retention and tenant isolation. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class StoredFileIT {

    private static final byte[] PNG = bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R');
    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SCRIPT = "#!/bin/sh\nrm -rf /\n".getBytes(StandardCharsets.US_ASCII);

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final StoredFiles storedFiles;
    private final DueWorkJob retention;
    private final AuditLog audit;
    private final Path storageRoot;

    @Autowired
    StoredFileIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            StoredFiles storedFiles,
            List<DueWorkJob> jobs,
            AuditLog audit,
            @Value("${societix.files.local.root}") Path storageRoot) {
        this.audit = audit;
        this.storageRoot = storageRoot;
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.storedFiles = storedFiles;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.retention = jobs.stream().filter(job -> job.jobKey().equals("platform.file-retention")).findFirst().orElseThrow();
    }

    // Acceptance: POST /uploads returns a signed upload URL and fileId; complete moves it to AVAILABLE.
    // Acceptance: each file starts PENDING_UPLOAD and carries a retention class and delete_after.
    @Test
    void anUploadStartsPendingIsScannedAndBecomesAvailable() throws Exception {
        Member owner = owner(fixtures.society());

        JsonNode begun = fixtures.read(begin(owner, "TICKET_PHOTO", "image/png", PNG.length)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_UPLOAD"))
                .andExpect(jsonPath("$.retentionClass").value("OPERATIONAL"))
                .andExpect(jsonPath("$.deleteAfter").isNotEmpty())
                .andExpect(jsonPath("$.upload.method").value("PUT"))
                .andExpect(jsonPath("$.upload.headers.Content-Type").value("image/png"))
                .andReturn().getResponse().getContentAsString());
        UUID fileId = UUID.fromString(begun.get("fileId").asString());
        URI link = URI.create(begun.get("upload").get("url").asString());
        assertThat(Instant.parse(begun.get("upload").get("expiresAt").asString()))
                .isCloseTo(Instant.now().plus(Duration.ofMinutes(15)), within(1, ChronoUnit.MINUTES));
        // Object keys are opaque ids: the link names neither the file, the society nor the purpose.
        assertThat(link.getPath()).matches("/files/local/[0-9a-f-]{36}").doesNotContain(fileId.toString());

        perform(post("/api/v1/uploads/{id}/complete", fileId), owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"));
        mockMvc.perform(put(link).contentType(MediaType.IMAGE_PNG).content(PNG)).andExpect(status().isNoContent());
        perform(post("/api/v1/uploads/{id}/complete", fileId), owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.sha256").value(sha256(PNG)))
                .andExpect(jsonPath("$.upload").isEmpty());

        // The Location of the create resolves, and shows status only: no content and no download link.
        String read = perform(get("/api/v1/uploads/{id}", fileId), owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertThat(read).doesNotContain("/files/local/");
        assertThat(row(owner.tenant(), fileId))
                .containsEntry("status", "AVAILABLE")
                .containsEntry("sniffed_type", "image/png")
                .containsEntry("purpose", "TICKET_PHOTO");
    }

    // Acceptance: complete moves a file to REJECTED when its content is not what was declared.
    @Test
    void contentThatIsNotTheDeclaredTypeIsRejectedAndItsBytesRemoved() throws Exception {
        Member owner = owner(fixtures.society());

        UUID disguised = upload(owner, "TICKET_PHOTO", "image/png", SCRIPT);
        perform(post("/api/v1/uploads/{id}/complete", disguised), owner)
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("UNRECOGNISED_CONTENT"));
        UUID mislabelled = upload(owner, "RECEIPT_PROOF", "image/png", PDF);
        perform(post("/api/v1/uploads/{id}/complete", mislabelled), owner)
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("TYPE_MISMATCH"));

        // A rejected file can never be attached, so it can never be downloaded.
        OwnerRecord ticket = ticket();
        assertThatThrownBy(() -> attach(owner, disguised, FilePurpose.TICKET_PHOTO, ticket))
                .isInstanceOf(BadRequestException.class);
        assertThat(row(owner.tenant(), disguised).get("delete_after")).isNotNull();
    }

    // Acceptance: content types are allow-listed, and an upload over the purpose's size limit is refused.
    @Test
    void uploadsOutsideThePurposeRulesAreRefusedBeforeALinkIsIssued() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = owner(tenant);

        refused(begin(owner, "TICKET_PHOTO", "image/png", FilePurpose.TICKET_PHOTO.maxBytes() + 1));
        refused(begin(owner, "TICKET_PHOTO", "image/png", 0));
        refused(begin(owner, "TICKET_PHOTO", "application/pdf", 100));
        refused(begin(owner, "DOCUMENT", "application/zip", 100));
        refused(begin(owner, "DOCUMENT", "text/html", 100));
        refused(begin(owner, "BILL_PDF", "application/pdf", 100));
        refused(begin(owner, "REPORT_EXPORT", "text/csv", 100));
        refused(begin(owner, "SELFIE", "image/png", 100));
        begin(fixtures.member(tenant, "AUDITOR"), "DOCUMENT", "application/pdf", 100).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/uploads").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"DOCUMENT\",\"contentType\":\"application/pdf\",\"size\":100}"))
                .andExpect(status().isUnauthorized());
        assertThat(fixtures.count(tenant, "stored_file", "true")).isZero();
    }

    @Test
    void staffMayOnlyUploadForTheirAssignedPurpose() throws Exception {
        UUID tenant = fixtures.society();
        Member manager = fixtures.memberOfType(tenant, "STAFF", "FACILITY_MANAGER");
        Member accountant = fixtures.memberOfType(tenant, "STAFF", "ACCOUNTANT");
        UUID photo = available(manager, "TICKET_PHOTO", "image/png", PNG);
        UUID receipt = available(accountant, "RECEIPT_PROOF", "application/pdf", PDF);
        perform(get("/api/v1/uploads/{id}", photo), manager).andExpect(status().isOk());
        perform(get("/api/v1/uploads/{id}", receipt), accountant).andExpect(status().isOk());
        begin(manager, "RECEIPT_PROOF", "application/pdf", PDF.length).andExpect(status().isForbidden());
        begin(accountant, "TICKET_PHOTO", "image/png", PNG.length).andExpect(status().isForbidden());
        for (Member staff : List.of(manager, accountant)) {
            begin(staff, "DOCUMENT", "application/pdf", PDF.length).andExpect(status().isForbidden());
        }
        perform(get("/api/v1/uploads/{id}", receipt), manager).andExpect(status().isNotFound());
        assertThat(fixtures.count(tenant, "stored_file", "true")).isEqualTo(2);
    }

    @Test
    void rejectionClosesEverySignedPutForTheObjectEvenAfterItsBytesAreRemoved() throws Exception {
        Member owner = owner(fixtures.society());
        String key = UUID.randomUUID().toString();
        JsonNode response = fixtures.read(begin(owner, "TICKET_PHOTO", "image/png", SCRIPT.length, key)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        UUID id = UUID.fromString(response.get("fileId").asString());
        URI link = URI.create(response.get("upload").get("url").asString());
        URI retry = link(begin(owner, "TICKET_PHOTO", "image/png", SCRIPT.length, key));
        mockMvc.perform(put(tampered(link, "tenant", fixtures.society().toString())).contentType(MediaType.IMAGE_PNG)
                        .content(SCRIPT)).andExpect(status().isForbidden());
        mockMvc.perform(put(link).contentType(MediaType.IMAGE_PNG).content(SCRIPT)).andExpect(status().isNoContent());
        perform(post("/api/v1/uploads/{id}/complete", id), owner)
                .andExpect(jsonPath("$.status").value("REJECTED"));
        Path object = objectPath(owner.tenant(), id);
        assertThat(object).doesNotExist();
        for (URI used : List.of(link, retry)) {
            mockMvc.perform(put(used).contentType(MediaType.IMAGE_PNG).content(PNG)).andExpect(status().isConflict());
            assertThat(object).doesNotExist();
        }
    }

    @Test
    void anUploadLinkTakesOneUploadOfTheSignedTypeAndSize() throws Exception {
        Member owner = owner(fixtures.society());
        URI link = link(begin(owner, "TICKET_PHOTO", "image/png", PNG.length));

        mockMvc.perform(put(tampered(link, "max", "999999")).contentType(MediaType.IMAGE_PNG).content(PNG))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(tampered(link, "expires", "9999999999")).contentType(MediaType.IMAGE_PNG).content(PNG))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(tampered(link, "sig", "AAAA")).contentType(MediaType.IMAGE_PNG).content(PNG))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(link).contentType(MediaType.APPLICATION_PDF).content(PDF))
                .andExpect(status().isUnsupportedMediaType());
        mockMvc.perform(put(link).contentType(MediaType.IMAGE_PNG).content(new byte[PNG.length + 1]))
                .andExpect(status().is(413));
        mockMvc.perform(put(link).contentType(MediaType.IMAGE_PNG).content(PNG)).andExpect(status().isNoContent());
        // The link is spent: nothing can replace bytes that may already have been scanned.
        mockMvc.perform(put(link).contentType(MediaType.IMAGE_PNG).content(PNG)).andExpect(status().isConflict());
        // An upload link does not read the object back.
        mockMvc.perform(get(link)).andExpect(status().is4xxClientError());
    }

    // Acceptance: files are downloadable only through their owning resource, as a grant that expires
    // in 5 minutes.
    @Test
    void aFileIsDownloadedOnlyThroughItsOwnerAsAFiveMinuteGrant() throws Exception {
        Member owner = owner(fixtures.society());
        UUID fileId = available(owner, "TICKET_PHOTO", "image/png", PNG);
        OwnerRecord ticket = ticket();

        // Unattached, the file belongs to no record, so no record can hand it out.
        assertNotFound(() -> grant(owner, fileId, ticket));
        attach(owner, fileId, FilePurpose.TICKET_PHOTO, ticket);

        assertThatThrownBy(() -> storedFiles.grant(owner.tenant(), fileId, ticket))
                .isInstanceOf(AccessDeniedException.class);
        // The authorized reader, who may differ from the uploader, is the actor.
        Member reader = owner(owner.tenant());
        DownloadGrant grant = grant(reader, fileId, ticket);
        assertThat(grant.expiresAt()).isBetween(Instant.now().plus(Duration.ofMinutes(4)), Instant.now().plus(Duration.ofMinutes(5)));
        mockMvc.perform(get(grant.url()))
                .andExpect(status().isOk())
                .andExpect(content().bytes(PNG))
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment; filename=\"ticket-photo-")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));

        mockMvc.perform(get(tampered(grant.url(), "expires", "9999999999"))).andExpect(status().isForbidden());
        mockMvc.perform(get(tampered(grant.url(), "type", "text/html"))).andExpect(status().isForbidden());
        mockMvc.perform(get(URI.create("http://localhost/files/local/" + UUID.randomUUID()))).andExpect(status().is4xxClientError());
        // Another record, even of the same kind, cannot issue a grant for it.
        assertNotFound(() -> grant(owner, fileId, ticket()));
        assertNotFound(() -> grant(owner, fileId, new OwnerRecord("document", ticket.id())));
        assertThat(fixtures.count(owner.tenant(), "access_log", "kind = 'DOWNLOAD'")).isOne();
        assertThat(fixtures.count(owner.tenant(), "access_log",
                "kind = 'DOWNLOAD' AND actor_identity_id = ? AND actor_membership_id = ?"
                        + " AND subject_type = 'stored_file' AND subject_id = ? AND purpose = ?",
                reader.userId(), reader.membershipId(), fileId, "Download grant for TICKET_PHOTO")).isOne();
    }

    @Test
    void attachingStartsRetentionAndAFileKeepsItsFirstOwner() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = owner(tenant);
        Member neighbour = owner(tenant);
        UUID photo = available(owner, "TICKET_PHOTO", "image/png", PNG);
        UUID bylaws = available(owner, "DOCUMENT", "application/pdf", PDF);
        OwnerRecord ticket = ticket();

        assertThatThrownBy(() -> attach(neighbour, photo, FilePurpose.TICKET_PHOTO, ticket))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> attach(owner, photo, FilePurpose.RECEIPT_PROOF, ticket))
                .isInstanceOf(BadRequestException.class);
        attach(owner, photo, FilePurpose.TICKET_PHOTO, ticket);
        attach(owner, photo, FilePurpose.TICKET_PHOTO, ticket);
        OwnerRecord anotherTicket = ticket();
        assertThatThrownBy(() -> attach(owner, photo, FilePurpose.TICKET_PHOTO, anotherTicket))
                .isInstanceOf(BadRequestException.class);
        attach(owner, bylaws, FilePurpose.DOCUMENT, new OwnerRecord("document", UUID.randomUUID()));

        assertThat(((java.sql.Timestamp) row(tenant, photo).get("delete_after")).toInstant())
                .isCloseTo(Instant.now().plus(Duration.ofDays(365)), within(2, ChronoUnit.DAYS));
        assertThat(row(tenant, photo)).containsEntry("owner_record_id", ticket.id());
        assertThat(row(tenant, bylaws).get("delete_after")).isNull();
        // The database refuses a second owner even if a caller bypasses the service.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                        "update stored_file set owner_record_id = ? where id = ?", UUID.randomUUID(), photo)))
                .hasRootCauseInstanceOf(SQLException.class)
                .rootCause().hasMessageContaining("keeps its owner");
    }

    // Mandatory idempotency: a repeated create or command causes no duplicate effect.
    @Test
    void repeatingACreateOrACompleteCausesNoSecondEffect() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = owner(tenant);
        String key = UUID.randomUUID().toString();

        String first = fileId(begin(owner, "DOCUMENT", "application/pdf", PDF.length, key)
                .andExpect(header().doesNotExist("Idempotent-Replayed")));
        String again = fileId(begin(owner, "DOCUMENT", "application/pdf", PDF.length, key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", "/api/v1/uploads/" + first)));
        assertThat(again).isEqualTo(first);
        assertThat(fixtures.count(tenant, "stored_file", "true")).isEqualTo(1);
        begin(owner, "CONTRACT", "application/pdf", PDF.length, key)
                .andExpect(header().doesNotExist("Idempotent-Replayed"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        // The same key from another member is a different request.
        assertThat(fileId(begin(owner(tenant), "DOCUMENT", "application/pdf", PDF.length, key))).isNotEqualTo(first);

        mockMvc.perform(put(link(begin(owner, "DOCUMENT", "application/pdf", PDF.length, key)))
                        .contentType(MediaType.APPLICATION_PDF).content(PDF))
                .andExpect(status().isNoContent());
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post("/api/v1/uploads/{id}/complete", first), owner)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("AVAILABLE"));
        }
        // A replay after completion returns the same file and no new link.
        begin(owner, "DOCUMENT", "application/pdf", PDF.length, key)
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.fileId").value(first))
                .andExpect(jsonPath("$.upload").isEmpty());
    }

    @Test
    void aPersistentStorageFailureDoesNotStarveOtherFilesAndIsRetriedNextRun() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = owner(tenant);
        for (int i = 0; i < 2; i++) {
            begin(owner, "DOCUMENT", "application/pdf", PDF.length).andExpect(status().isCreated());
        }
        List<UUID> files = fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("UPDATE stored_file SET delete_after = now() - interval '1 minute' WHERE tenant_id = ?",
                    tenant);
            return jdbcTemplate.queryForList("SELECT id FROM stored_file WHERE tenant_id = ? ORDER BY id", UUID.class, tenant);
        });
        UUID stuck = files.getFirst();
        UUID next = files.getLast();
        // A nonempty directory cannot be deleted by the local adapter, even when running as root.
        Path object = Files.createDirectories(objectPath(tenant, stuck));
        Path marker = Files.createFile(object.resolve("busy"));
        try {
            retention.runDueWork();
            retention.runDueWork();
            assertThat(row(tenant, stuck)).containsEntry("status", "PENDING_UPLOAD");
            assertThat(row(tenant, next)).containsEntry("status", "DELETED");
            assertThat(fixtures.count(tenant, "audit_log", "operation_id = ?", stuck)).isZero();
            assertThat(fixtures.count(tenant, "audit_log", "operation_id = ?", next)).isOne();
        } finally {
            Files.deleteIfExists(marker);
        }
        retention.runDueWork();
        assertThat(row(tenant, stuck)).containsEntry("status", "DELETED");
        assertThat(fixtures.count(tenant, "audit_log", "operation_id = ?", stuck)).isOne();
        assertThat(object).doesNotExist();
    }

    // Acceptance: a retention job deletes expired files and writes an audit entry.
    @Test
    void theRetentionJobDeletesExpiredFilesOnceAndAuditsEachDeletion() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = owner(tenant);
        OwnerRecord ticket = ticket();
        UUID expired = available(owner, "TICKET_PHOTO", "image/png", PNG);
        UUID kept = available(owner, "TICKET_PHOTO", "image/png", PNG);
        UUID abandoned = UUID.fromString(fileId(begin(owner, "DOCUMENT", "application/pdf", PDF.length)));
        attach(owner, expired, FilePurpose.TICKET_PHOTO, ticket);
        attach(owner, kept, FilePurpose.TICKET_PHOTO, ticket);
        DownloadGrant grant = grant(owner, expired, ticket);
        fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update stored_file set delete_after = now() - interval '1 second' where id in (?, ?)", expired, abandoned));

        // Past its retention a file is already unavailable, even before the job runs.
        assertNotFound(() -> grant(owner, expired, ticket));
        retention.runDueWork();
        retention.runDueWork();

        assertThat(row(tenant, expired)).containsEntry("status", "DELETED");
        assertThat(row(tenant, expired).get("deleted_at")).isNotNull();
        assertThat(row(tenant, abandoned)).containsEntry("status", "DELETED");
        assertThat(row(tenant, kept)).containsEntry("status", "AVAILABLE");
        mockMvc.perform(get(grant.url())).andExpect(status().isNotFound());
        mockMvc.perform(get(grant(owner, kept, ticket).url())).andExpect(status().isOk());
        assertThat(fixtures.count(tenant, "audit_log", "action = 'DATA_DELETED' and operation_id = ?", expired)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "audit_log", "action = 'DATA_DELETED' and operation_id = ?", abandoned)).isEqualTo(1);
        assertThat(fixtures.count(tenant, "audit_log", "action = 'DATA_DELETED' and operation_id = ?", kept)).isZero();
        fixtures.inTenant(tenant, () -> {
            var filter = new AuditLog.Filter("stored_file", expired, null, null, null);
            assertThat(audit.page(tenant, filter, 0, 10)).singleElement().satisfies(entry -> {
                assertThat(entry.action()).isEqualTo("DATA_DELETED");
                assertThat(entry.operationId()).isEqualTo(expired);
            });
            assertThat(audit.verify(tenant, audit.checkpoint(tenant).orElseThrow()).valid()).isTrue();
            return null;
        });
        perform(get("/api/v1/uploads/{id}", expired), owner).andExpect(status().isNotFound());
        // A deleted file is final.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                        "update stored_file set status = 'AVAILABLE', deleted_at = null where id = ?", expired)))
                .hasRootCauseInstanceOf(SQLException.class);
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's files.
    @Test
    void anotherSocietyAndAnotherMemberCannotReachAFile() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member ownerA = owner(tenantA);
        Member neighbourA = owner(tenantA);
        Member ownerB = owner(tenantB);
        UUID fileId = available(ownerA, "TICKET_PHOTO", "image/png", PNG);
        OwnerRecord ticket = ticket();
        attach(ownerA, fileId, FilePurpose.TICKET_PHOTO, ticket);

        for (Member stranger : List.of(ownerB, neighbourA)) {
            perform(get("/api/v1/uploads/{id}", fileId), stranger)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"));
            perform(post("/api/v1/uploads/{id}/complete", fileId), stranger).andExpect(status().isNotFound());
        }
        assertNotFound(() -> grant(ownerB, fileId, ticket));
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> {
                    storedFiles.attach(tenantB, fileId, FilePurpose.TICKET_PHOTO, ticket(), ownerB.membershipId());
                    return null;
                })).isInstanceOf(BadRequestException.class);

        assertThat(fixtures.count(tenantA, "stored_file", "id = ?", fileId)).isEqualTo(1);
        assertThat(fixtures.count(tenantB, "stored_file", "true")).isZero();
        assertThat(fixtures.count(tenantB, "access_log", "kind = 'DOWNLOAD'")).isZero();
        assertThat(fixtures.count(null, "stored_file", "true")).isZero();
        assertThat(fixtures.count("not-a-society", "stored_file", "true")).isZero();
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update stored_file set delete_after = now() where id = ?", fileId))).isZero();
        assertThatThrownBy(() -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                        "insert into stored_file (tenant_id, id, purpose, declared_type, size_bytes, retention_class,"
                                + " object_key, created_by) values (?, ?, 'DOCUMENT', 'application/pdf', 1, 'PERMANENT', ?, ?)",
                        tenantA, UUID.randomUUID(), UUID.randomUUID(), ownerA.membershipId())))
                .hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo("42501");
        // The application role cannot remove a file's metadata at all.
        assertThatThrownBy(() -> fixtures.inTenant(tenantA, () -> jdbcTemplate.update("delete from stored_file where id = ?", fileId)))
                .hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo("42501");
    }

    // SOC-168: a file Societix renders itself is stored available, attached like an upload, and its bytes
    // are removed again when the transaction that stored it rolls back.
    @Test
    void aFileSocietixProducesIsStoredAvailableAndRemovedWhenItsTransactionRollsBack() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER", "SECRETARY");
        UUID tenant = member.tenant();
        StoredFiles.Stored stored = fixtures.inTenant(tenant, () -> storedFiles.store(
                tenant, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, PDF, member.membershipId()));
        assertThat(stored.sha256()).isEqualTo(sha256(PDF));
        assertThat(stored.sizeBytes()).isEqualTo(PDF.length);
        assertThat(row(tenant, stored.fileId()))
                .containsEntry("status", "AVAILABLE")
                .containsEntry("sniffed_type", "application/pdf")
                .containsEntry("created_by", member.membershipId());
        assertThat(Files.readAllBytes(objectPath(tenant, stored.fileId()))).isEqualTo(PDF);
        OwnerRecord record = new OwnerRecord("society_document_version", UUID.randomUUID());
        attach(member, stored.fileId(), FilePurpose.DOCUMENT, record);
        assertThat(row(tenant, stored.fileId())).containsEntry("delete_after", null);

        // Bytes that are not the declared type, or a type the purpose does not allow, are refused.
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> storedFiles.store(
                        tenant, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, SCRIPT, member.membershipId())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> storedFiles.store(
                        tenant, FilePurpose.TICKET_PHOTO, FilePurpose.ContentTypes.PDF, PDF, member.membershipId())))
                .isInstanceOf(IllegalArgumentException.class);
        // Outside a transaction there is nothing to store into.
        assertThatThrownBy(() -> storedFiles.store(
                        tenant, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, PDF, member.membershipId()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);

        Path[] rolledBack = new Path[1];
        assertThatThrownBy(() -> fixtures.inTenant(tenant, () -> {
            StoredFiles.Stored lost = storedFiles.store(
                    tenant, FilePurpose.DOCUMENT, FilePurpose.ContentTypes.PDF, PDF, member.membershipId());
            String key = jdbcTemplate.queryForObject(
                    "select object_key::text from stored_file where id = ?", String.class, lost.fileId());
            rolledBack[0] = storageRoot.resolve(key.substring(0, 2)).resolve(key);
            assertThat(rolledBack[0]).exists();
            throw new IllegalStateException("roll back");
        })).hasMessage("roll back");
        assertThat(rolledBack[0]).doesNotExist();
        assertThat(fixtures.count(tenant, "stored_file", "true")).isOne();
    }

    private Member owner(UUID tenant) {
        return fixtures.member(tenant, "OWNER");
    }

    private static OwnerRecord ticket() {
        return new OwnerRecord("ticket", UUID.randomUUID());
    }

    private ResultActions begin(Member member, String purpose, String contentType, long size) throws Exception {
        return begin(member, purpose, contentType, size, null);
    }

    private ResultActions begin(Member member, String purpose, String contentType, long size, String key) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/v1/uploads").contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("purpose", purpose, "contentType", contentType, "size", size)));
        return perform(key == null ? request : request.header("Idempotency-Key", key), member);
    }

    private UUID upload(Member member, String purpose, String contentType, byte[] content) throws Exception {
        JsonNode begun = fixtures.read(begin(member, purpose, contentType, content.length)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mockMvc.perform(put(URI.create(begun.get("upload").get("url").asString()))
                        .contentType(MediaType.parseMediaType(contentType)).content(content))
                .andExpect(status().isNoContent());
        return UUID.fromString(begun.get("fileId").asString());
    }

    private UUID available(Member member, String purpose, String contentType, byte[] content) throws Exception {
        UUID fileId = upload(member, purpose, contentType, content);
        perform(post("/api/v1/uploads/{id}/complete", fileId), member).andExpect(jsonPath("$.status").value("AVAILABLE"));
        return fileId;
    }

    private DownloadGrant grant(Member requester, UUID fileId, OwnerRecord owner) {
        try (var ignored = RequestTenantContext.bind(requester.tenant(), requester.userId())) {
            return storedFiles.grant(requester.tenant(), fileId, owner);
        }
    }

    private void attach(Member member, UUID fileId, FilePurpose purpose, OwnerRecord owner) {
        fixtures.inTenant(member.tenant(), () -> {
            storedFiles.attach(member.tenant(), fileId, purpose, owner, member.membershipId());
            return null;
        });
    }

    private Path objectPath(UUID tenant, UUID fileId) {
        String key = row(tenant, fileId).get("object_key").toString();
        return storageRoot.resolve(key.substring(0, 2)).resolve(key);
    }

    private Map<String, Object> row(UUID tenant, UUID fileId) {
        return fixtures.inTenant(tenant, () -> jdbcTemplate.queryForMap("select * from stored_file where id = ?", fileId));
    }

    private String fileId(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString()).get("fileId").asString();
    }

    private URI link(ResultActions result) throws Exception {
        return URI.create(fixtures.read(result.andReturn().getResponse().getContentAsString())
                .get("upload").get("url").asString());
    }

    private static URI tampered(URI link, String parameter, String value) {
        return UriComponentsBuilder.fromUri(link).replaceQueryParam(parameter, value).build(true).toUri();
    }

    private static void refused(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                exception -> assertThat(exception.getStatusCode().value()).isEqualTo(404));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }
}
