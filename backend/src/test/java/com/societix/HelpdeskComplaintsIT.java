package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-221 complaint tickets: categories, reference, unit or common area, comments, transitions and reopen. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class HelpdeskComplaintsIT {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
    private static final String TICKET = "/api/v1/tickets/{id}";
    private static final String TRANSITIONS = "/api/v1/tickets/{id}/transitions";
    private static final String REOPEN = "/api/v1/tickets/{id}/reopen";
    private static final String KEY = "Idempotency-Key";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    /** The schema owner, to move a closing time into the past; the runtime role cannot change a closed ticket. */
    private final JdbcTemplate schemaOwner;

    @Autowired
    HelpdeskComplaintsIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                         JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    // Acceptance: a resident raises a ticket for their unit or a common area and sees its reference
    // (and its due time once SOC-222 ships). Mandatory idempotency for the create.
    @Test
    void aResidentRaisesATicketForTheirUnitOrACommonAreaAndSeesItsReference() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        UUID flat = unit(tenant, owner);
        UUID otherFlat = unit(tenant, neighbour);
        UUID maintenance = category(owner, "Maintenance");
        String key = UUID.randomUUID().toString();
        Map<String, Object> leak = ticket("Kitchen tap leaking", maintenance, "unitId", flat, "priority", "HIGH");

        String raised = perform(post("/api/v1/tickets").header(KEY, key), owner, leak)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reference").value(org.hamcrest.Matchers.matchesPattern("T-\\d{4}-000001")))
                .andExpect(jsonPath("$.unitId").value(flat.toString()))
                .andExpect(jsonPath("$.category").value("Maintenance"))
                .andExpect(jsonPath("$.priority").value("HIGH"))
                .andExpect(jsonPath("$.visibility").value("PRIVATE"))
                .andExpect(jsonPath("$.version").value(0))
                // No SLA policy yet (SOC-222), so no due time is shown.
                .andExpect(jsonPath("$.firstResponseDueAt").isEmpty())
                .andExpect(jsonPath("$.resolutionDueAt").isEmpty())
                .andReturn().getResponse().getContentAsString();
        UUID id = id(raised);
        // The same key and request returns the first ticket; the key with another request is refused.
        perform(post("/api/v1/tickets").header(KEY, key), owner, leak)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(id.toString()));
        perform(post("/api/v1/tickets").header(KEY, key), owner, ticket("Another", maintenance, "unitId", flat))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        assertThat(fixtures.count(tenant, "ticket", "true")).isEqualTo(1);

        // A common area, shown to the whole society, takes the next reference.
        UUID lift = id(perform(post("/api/v1/tickets"), owner,
                ticket("Lift B stuck", maintenance, "locationLabel", "Block B lift", "visibility", "COMMUNITY"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reference").value(org.hamcrest.Matchers.endsWith("-000002")))
                .andExpect(jsonPath("$.unitId").isEmpty())
                .andExpect(jsonPath("$.locationLabel").value("Block B lift"))
                .andReturn().getResponse().getContentAsString());

        // Neither a place, nor someone else's unit, nor a flat's complaint shown to everyone.
        refused(perform(post("/api/v1/tickets"), owner, ticket("Nowhere", maintenance)));
        refused(perform(post("/api/v1/tickets"), owner, ticket("Not mine", maintenance, "unitId", otherFlat)));
        refused(perform(post("/api/v1/tickets"), owner,
                ticket("Mine, to all", maintenance, "unitId", flat, "visibility", "COMMUNITY")));
        refused(perform(post("/api/v1/tickets"), owner, ticket("No such category", UUID.randomUUID(), "unitId", flat)));
        // The committee raises a ticket for any unit.
        perform(post("/api/v1/tickets"), fixtures.member(tenant, "SECRETARY"),
                ticket("Reported at the office", maintenance, "unitId", otherFlat)).andExpect(status().isCreated());

        // Every member reads a COMMUNITY ticket; a PRIVATE one stays with its reporter and the committee.
        perform(get(TICKET, lift), neighbour).andExpect(status().isOk());
        perform(get(TICKET, id), neighbour).andExpect(status().isNotFound());
        perform(get("/api/v1/tickets/community"), neighbour)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(lift.toString()))
                .andExpect(jsonPath("$.items[0].description").isEmpty());
        perform(get("/api/v1/tickets/mine"), owner).andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    void concurrentFirstCategoryReadsAllSeeTheSameSixDefaults() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        assertThat(fixtures.count(tenant, "ticket_category", "true")).isZero();

        int readers = 8;
        CountDownLatch ready = new CountDownLatch(readers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(readers);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int index = 0; index < readers; index++) {
                results.add(executor.submit(() -> {
                    var request = get("/api/v1/ticket-categories").with(fixtures.as(owner));
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return mockMvc.perform(request)
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items.length()").value(6))
                            .andReturn().getResponse().getContentAsString();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            String categories = results.getFirst().get(20, TimeUnit.SECONDS);
            for (Future<String> result : results) {
                assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(categories);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(fixtures.count(tenant, "ticket_category", "true")).isEqualTo(6);
        assertThat(fixtures.count(tenant, "ticket_category", "legacy_code is not null")).isEqualTo(6);
    }

    @Test
    void ticketCreationAcceptsALegacyCategoryCodeAfterRenaming() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID maintenance = category(owner, "Maintenance");
        perform(patch("/api/v1/ticket-categories/{id}", maintenance), secretary, Map.of("name", "Repairs"))
                .andExpect(status().isOk());

        for (String category : List.of("MAINTENANCE", "repairs")) {
            perform(post("/api/v1/tickets"), owner, Map.of(
                    "title", "Lobby light", "description", "The light is out",
                    "locationLabel", "Lobby", "category", category))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.categoryId").value(maintenance.toString()))
                    .andExpect(jsonPath("$.category").value("Repairs"));
        }
        perform(patch("/api/v1/ticket-categories/{id}", maintenance), secretary, Map.of("active", false))
                .andExpect(status().isOk());
        refused(perform(post("/api/v1/tickets"), owner, Map.of(
                "title", "Another light", "description", "The other light is out",
                "locationLabel", "Lobby", "category", "MAINTENANCE")));
    }

    // Acceptance: categories are rows, not a CHECK enum; foreign keys include tenant_id.
    @Test
    void categoriesAreRowsTheCommitteeAddsRenamesAndTurnsOff() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID flat = unit(tenant, owner);

        // A society starts with the six categories the fixed list had.
        perform(get("/api/v1/ticket-categories"), owner)
                .andExpect(jsonPath("$.items.length()").value(6))
                .andExpect(jsonPath("$.items[?(@.name == 'Other')].active").value(true));
        UUID maintenance = category(owner, "Maintenance");
        String key = UUID.randomUUID().toString();
        Map<String, Object> plumbing = Map.of("name", "Plumbing", "parentId", maintenance);
        UUID sub = id(perform(post("/api/v1/ticket-categories").header(KEY, key), secretary, plumbing)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.parentId").value(maintenance.toString()))
                .andReturn().getResponse().getContentAsString());
        perform(post("/api/v1/ticket-categories").header(KEY, key), secretary, plumbing)
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(sub.toString()));
        perform(post("/api/v1/ticket-categories").header(KEY, UUID.randomUUID().toString()), secretary, plumbing)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-HELPDESK"));
        perform(post("/api/v1/ticket-categories").header(KEY, UUID.randomUUID().toString()), owner, Map.of("name", "X"))
                .andExpect(status().isForbidden());
        refused(perform(post("/api/v1/ticket-categories").header(KEY, UUID.randomUUID().toString()), secretary,
                Map.of("name", "Taps", "parentId", sub)));
        UUID pets = id(perform(post("/api/v1/ticket-categories").header(KEY, UUID.randomUUID().toString()), secretary,
                Map.of("name", "Pets")).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());

        // A ticket takes a category and a subcategory of it; a subcategory of another category is refused.
        perform(post("/api/v1/tickets"), owner, ticket("Tap", maintenance, "unitId", flat, "subcategoryId", sub))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.subcategory").value("Plumbing"));
        refused(perform(post("/api/v1/tickets"), owner, ticket("Dog", pets, "unitId", flat, "subcategoryId", sub)));
        refused(perform(post("/api/v1/tickets"), owner, ticket("Sub as category", sub, "unitId", flat)));

        // Renamed and turned off, never deleted; a category that is off takes no new ticket.
        perform(patch("/api/v1/ticket-categories/{id}", pets), secretary, Map.of("name", "Pets and animals", "active", false))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Pets and animals"))
                .andExpect(jsonPath("$.active").value(false));
        perform(patch("/api/v1/ticket-categories/{id}", pets), secretary, Map.of("name", "Security"))
                .andExpect(status().isConflict());
        refused(perform(post("/api/v1/tickets"), owner, ticket("Dog", pets, "unitId", flat)));
        assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "delete from ticket_category where id = ?", pets)));

        // A custom category stays authoritative while old readers see a supported enum value.
        UUID custom = id(perform(post("/api/v1/ticket-categories").header(KEY, UUID.randomUUID().toString()),
                secretary, Map.of("name", "Waste collection")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        UUID complaint = id(perform(post("/api/v1/tickets"), owner,
                ticket("Missed collection", custom, "unitId", flat)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.category").value("Waste collection"))
                .andReturn().getResponse().getContentAsString());
        assertThat(fixtures.count(tenant, "ticket", "id = ? and category_id = ? and category = 'OTHER'", complaint, custom))
                .isEqualTo(1);
        // Every foreign key of the ticket tables carries tenant_id.
        assertThat(jdbcTemplate.queryForList("""
                select conrelid::regclass || '.' || conname from pg_constraint
                where contype = 'f' and conrelid::regclass::text like 'ticket%' and confrelid::regclass::text <> 'society'
                    and not exists (select 1 from unnest(conkey) key join pg_attribute attribute
                        on attribute.attrelid = conrelid and attribute.attnum = key where attribute.attname = 'tenant_id')
                """, String.class)).isEmpty();
    }

    // Acceptance: POST /api/v1/tickets/{id}/comments, /transitions {target, reason, expectedVersion} and
    // /reopen work; reopening keeps the history. Mandatory idempotency for the commands.
    @Test
    void commentsTransitionsAndReopenWorkAndReopeningKeepsTheHistory() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "OWNER", "SECRETARY");
        UUID id = id(perform(post("/api/v1/tickets"), owner,
                ticket("Gate light out", category(owner, "Security"), "locationLabel", "Gate 2"))
                .andReturn().getResponse().getContentAsString());

        // Comments: the reporter and the committee only. A committee comment is the first response.
        String key = UUID.randomUUID().toString();
        for (int attempt = 0; attempt < 2; attempt++) {
            comment(secretary, id, key, "An electrician is booked for tomorrow")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.comments.length()").value(1))
                    .andExpect(jsonPath("$.comments[0].authorMembershipId").value(secretary.membershipId().toString()))
                    .andExpect(jsonPath("$.firstRespondedAt").isNotEmpty())
                    .andExpect(jsonPath("$.version").value(1));
        }
        comment(owner, id, UUID.randomUUID().toString(), "Thank you").andExpect(jsonPath("$.comments.length()").value(2));
        comment(neighbour, id, UUID.randomUUID().toString(), "Me too").andExpect(status().isNotFound());
        perform(post("/api/v1/tickets/{id}/comments", id), owner, Map.of("body", "No key")).andExpect(status().isBadRequest());

        // Transitions against the version: OPEN -> ASSIGNED -> IN_PROGRESS <-> PAUSED -> RESOLVED -> CLOSED.
        perform(put("/api/v1/tickets/{id}/assignee", id), secretary, Map.of("assigneeMembershipId", secretary.membershipId()))
                .andExpect(jsonPath("$.status").value("ASSIGNED"))
                .andExpect(jsonPath("$.version").value(3));
        transition(secretary, id, "IN_PROGRESS", 2)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        perform(post(TRANSITIONS, id), secretary, Map.of("target", "IN_PROGRESS")).andExpect(status().isBadRequest());
        transition(owner, id, "IN_PROGRESS", 3).andExpect(status().isForbidden());
        long version = 3;
        for (String target : List.of("IN_PROGRESS", "PAUSED", "IN_PROGRESS", "RESOLVED")) {
            transition(secretary, id, target, version++).andExpect(status().isOk()).andExpect(jsonPath("$.status").value(target));
        }
        transition(secretary, id, "PAUSED", version).andExpect(status().isConflict());
        // ASSIGNED comes from giving the ticket an assignee, never from a transition.
        refused(transition(secretary, id, "ASSIGNED", version));
        // Repeating a move the ticket has already made changes nothing, whatever version is sent.
        transition(secretary, id, "RESOLVED", 0).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(version));
        // The version may also be sent as If-Match.
        mockMvc.perform(post(TRANSITIONS, id).header("If-Match", "\"" + version + "\"").with(fixtures.as(secretary))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"target\":\"CLOSED\",\"reason\":\"Fixed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.closedAt").isNotEmpty());
        comment(owner, id, UUID.randomUUID().toString(), "Still dark").andExpect(status().isConflict());

        // Reopen: the reporter only, with a reason; the history stays and gains one entry.
        perform(post(REOPEN, id), secretary, Map.of("reason", "x")).andExpect(status().isNotFound());
        perform(post(REOPEN, id), owner, Map.of()).andExpect(status().isBadRequest());
        int before = fixtures.count(tenant, "ticket_event", "ticket_id = ?", id);
        for (int attempt = 0; attempt < 2; attempt++) {
            perform(post(REOPEN, id), owner, Map.of("reason", "The light is out again"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("REOPENED"))
                    .andExpect(jsonPath("$.closedAt").isEmpty())
                    .andExpect(jsonPath("$.resolvedAt").isNotEmpty())
                    .andExpect(jsonPath("$.history[0].action").value("RAISED"))
                    .andExpect(jsonPath("$.history[-1:].action").value("REOPENED"))
                    .andExpect(jsonPath("$.history[-1:].fromStatus").value("CLOSED"))
                    .andExpect(jsonPath("$.history[-1:].note").value("The light is out again"))
                    .andExpect(jsonPath("$.comments.length()").value(2));
        }
        assertThat(fixtures.count(tenant, "ticket_event", "ticket_id = ?", id)).isEqualTo(before + 1);
        // Old readers can still deserialize the row and every history entry written by the new API.
        assertThat(fixtures.count(tenant, "ticket", "id = ? and status = 'OPEN' and workflow_status = 'REOPENED'", id))
                .isEqualTo(1);
        assertThat(fixtures.count(tenant, "ticket_event", "ticket_id = ? and (action not in ('RAISED', 'ASSIGNED',"
                + " 'STATUS_CHANGED') or from_status not in ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED')"
                + " or to_status not in ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED'))", id)).isZero();
        assertThat(fixtures.count(tenant, "outbox", "event_type = 'helpdesk.ticket.reopened'")).isEqualTo(1);
        assertThat(fixtures.count(tenant, "outbox", "event_type like 'helpdesk.ticket.%' and payload::text like '%light%'"))
                .isZero();
        // A reopened ticket is worked on again, and is an open item.
        perform(get("/api/v1/tickets"), secretary).andExpect(jsonPath("$.items[0].status").value("REOPENED"));
        perform(put("/api/v1/tickets/{id}/assignee", id), secretary,
                Map.of("assigneeMembershipId", fixtures.member(tenant, "OWNER", "COMMITTEE_MEMBER").membershipId()))
                .andExpect(jsonPath("$.status").value("ASSIGNED"));
    }

    // The reopen window is a society setting: 7 days by default, and 0 turns reopening off.
    @Test
    void aClosedTicketIsReopenedOnlyWithinTheSocietysWindow() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = category(owner, "Other");
        UUID late = closed(owner, secretary, category);
        UUID off = closed(owner, secretary, category);

        // Closed eight days ago: past the default of seven.
        schemaOwner.execute("SET session_replication_role = replica; UPDATE ticket SET closed_at = closed_at"
                + " - interval '8 days' WHERE id = '" + late + "'; SET session_replication_role = origin");
        perform(post(REOPEN, late), owner, Map.of("reason", "Too late"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-HELPDESK"));
        // The Secretary widens the window, and the same ticket can be reopened.
        setting(secretary, "30", 0).andExpect(status().isOk());
        perform(post(REOPEN, late), owner, Map.of("reason", "Within thirty days")).andExpect(status().isOk());
        setting(secretary, "91", 1).andExpect(status().isBadRequest());
        setting(secretary, "0", 1).andExpect(status().isOk());
        perform(post(REOPEN, off), owner, Map.of("reason", "Reopening is off")).andExpect(status().isConflict());
        assertThat(fixtures.count(tenant, "ticket", "id = ? and status = 'CLOSED'", off)).isEqualTo(1);
        // The database lets a closed ticket change only by being reopened.
        assertSqlState("23514", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                "update ticket set status = 'IN_PROGRESS', closed_at = null, version = version + 1 where id = ?", off)));
    }

    // Goal: stored-file attachments, downloaded only through the ticket by someone who may read it.
    @Test
    void aTicketCarriesPhotosThatOnlyItsReadersCanDownload() throws Exception {
        UUID tenant = fixtures.society();
        Member owner = fixtures.member(tenant, "OWNER");
        Member neighbour = fixtures.member(tenant, "OWNER");
        Member secretary = fixtures.member(tenant, "SECRETARY");
        UUID category = category(owner, "Maintenance");
        UUID photo = photo(owner);

        refused(perform(post("/api/v1/tickets"), owner,
                ticket("Not my photo", category, "locationLabel", "Lobby", "attachmentFileIds", List.of(photo(neighbour)))));
        assertThat(fixtures.count(tenant, "ticket", "true")).isZero();
        UUID id = id(perform(post("/api/v1/tickets"), owner,
                ticket("Seepage", category, "locationLabel", "Lobby", "attachmentFileIds", List.of(photo)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attachments[0].fileId").value(photo.toString()))
                .andExpect(jsonPath("$.attachments[0].commentId").isEmpty())
                .andReturn().getResponse().getContentAsString());
        // A file belongs to one ticket.
        refused(perform(post("/api/v1/tickets"), owner,
                ticket("Again", category, "locationLabel", "Lobby", "attachmentFileIds", List.of(photo))));

        UUID second = photo(secretary);
        perform(post("/api/v1/tickets/{id}/comments", id).header(KEY, UUID.randomUUID().toString()), secretary,
                Map.of("body", "After the repair", "attachmentFileIds", List.of(second)))
                .andExpect(jsonPath("$.attachments.length()").value(2))
                .andExpect(jsonPath("$.attachments[1].commentId").isNotEmpty());

        String download = "/api/v1/tickets/{id}/attachments/{file}/download";
        perform(post(download, id, photo), owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNotEmpty());
        perform(post(download, id, second), secretary).andExpect(status().isOk());
        perform(post(download, id, photo), neighbour).andExpect(status().isNotFound());
        perform(post(download, id, UUID.randomUUID()), owner).andExpect(status().isNotFound());
        assertThat(fixtures.count(tenant, "access_log", "kind = 'DOWNLOAD'")).isEqualTo(2);
        assertThat(fixtures.count(tenant, "stored_file", "owner_record_type = 'ticket' and owner_record_id = ?", id))
                .isEqualTo(2);
    }

    // Mandatory tenancy isolation for the new tables, read and write, failing closed.
    @Test
    void anotherSocietyCannotReadOrWriteTicketsCategoriesCommentsOrAttachments() throws Exception {
        UUID tenantA = fixtures.society();
        UUID tenantB = fixtures.society();
        Member ownerA = fixtures.member(tenantA, "OWNER");
        Member secretaryA = fixtures.member(tenantA, "SECRETARY");
        Member ownerB = fixtures.member(tenantB, "OWNER");
        Member secretaryB = fixtures.member(tenantB, "SECRETARY");
        UUID categoryA = category(ownerA, "Maintenance");
        UUID photoA = photo(ownerA);
        UUID ticketA = id(perform(post("/api/v1/tickets"), ownerA,
                ticket("A's ticket", categoryA, "locationLabel", "Lobby", "visibility", "COMMUNITY",
                        "attachmentFileIds", List.of(photoA))).andReturn().getResponse().getContentAsString());
        comment(ownerA, ticketA, UUID.randomUUID().toString(), "A's comment").andExpect(status().isOk());
        category(ownerB, "Maintenance");

        perform(get(TICKET, ticketA), ownerB).andExpect(status().isNotFound());
        perform(get("/api/v1/tickets/community"), ownerB).andExpect(jsonPath("$.items.length()").value(0));
        perform(get("/api/v1/ticket-categories/{id}", categoryA), ownerB).andExpect(status().isNotFound());
        comment(secretaryB, ticketA, UUID.randomUUID().toString(), "B's comment").andExpect(status().isNotFound());
        transition(secretaryB, ticketA, "CLOSED", 1).andExpect(status().isNotFound());
        perform(post(REOPEN, ticketA), ownerB, Map.of("reason", "x")).andExpect(status().isNotFound());
        perform(post("/api/v1/tickets/{id}/attachments/{file}/download", ticketA, photoA), secretaryB)
                .andExpect(status().isNotFound());
        perform(patch("/api/v1/ticket-categories/{id}", categoryA), secretaryB, Map.of("active", false))
                .andExpect(status().isNotFound());
        // Society A's category and photo are of no use in society B.
        refused(perform(post("/api/v1/tickets"), ownerB, ticket("B", categoryA, "locationLabel", "Lobby")));

        Map<String, Integer> rowsInA = Map.of("ticket_category", 6, "ticket_sequence", 1, "ticket_comment", 1,
                "ticket_attachment", 1);
        for (Map.Entry<String, Integer> table : rowsInA.entrySet()) {
            assertThat(fixtures.count(tenantA, table.getKey(), "true")).as(table.getKey()).isEqualTo(table.getValue());
            assertThat(fixtures.count(tenantB, table.getKey(), "tenant_id = ?", tenantA)).as(table.getKey()).isZero();
            assertThat(fixtures.count(null, table.getKey(), "true")).as(table.getKey()).isZero();
            assertThat(fixtures.count("not-a-society", table.getKey(), "true")).as(table.getKey()).isZero();
        }
        assertThat(fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "update ticket_category set active = false where id = ?", categoryA))).isZero();
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into ticket_category (tenant_id, id, name) values (?, ?, 'Planted')", tenantA, UUID.randomUUID())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into ticket_comment (tenant_id, id, ticket_id, author_membership_id, body) values (?, ?, ?, ?, 'x')",
                tenantA, UUID.randomUUID(), ticketA, ownerA.membershipId())));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into ticket_sequence (tenant_id, year, last_value) values (?, 2099, 5)", tenantA)));
        assertSqlState("42501", () -> fixtures.inTenant(tenantB, () -> jdbcTemplate.update(
                "insert into ticket_attachment (tenant_id, file_id, ticket_id, added_by_membership_id) values (?, ?, ?, ?)",
                tenantA, photoA, ticketA, ownerA.membershipId())));
        assertThat(fixtures.count(tenantA, "ticket", "id = ? and status = 'OPEN'", ticketA)).isEqualTo(1);
    }

    private UUID closed(Member reporter, Member committee, UUID category) throws Exception {
        UUID id = id(perform(post("/api/v1/tickets"), reporter, ticket("Bin not cleared", category, "locationLabel", "Bin area"))
                .andReturn().getResponse().getContentAsString());
        transition(committee, id, "CLOSED", 0).andExpect(status().isOk());
        return id;
    }

    private ResultActions setting(Member secretary, String value, long expectedVersion) throws Exception {
        return mockMvc.perform(put("/api/v1/society/settings/helpdesk.reopen_window_days").with(fixtures.as(secretary))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":" + value + ",\"expectedVersion\":" + expectedVersion + "}"));
    }

    private ResultActions comment(Member member, UUID ticket, String key, String body) throws Exception {
        return perform(post("/api/v1/tickets/{id}/comments", ticket).header(KEY, key), member, Map.of("body", body));
    }

    private ResultActions transition(Member member, UUID ticket, String target, long expectedVersion) throws Exception {
        return perform(post(TRANSITIONS, ticket), member, Map.of("target", target, "expectedVersion", expectedVersion));
    }

    /** The id of one of the society's top-level categories, by name. */
    private UUID category(Member member, String name) throws Exception {
        JsonNode items = fixtures.read(perform(get("/api/v1/ticket-categories"), member)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("items");
        for (JsonNode item : items) {
            if (item.get("name").asString().equals(name) && item.get("parentId").isNull()) {
                return UUID.fromString(item.get("id").asString());
            }
        }
        throw new AssertionError("No category " + name);
    }

    private static Map<String, Object> ticket(String title, UUID category, Object... fields) {
        Map<String, Object> body = new HashMap<>(Map.of("title", title, "description", "Details", "categoryId", category));
        for (int index = 0; index < fields.length; index += 2) {
            body.put((String) fields[index], fields[index + 1]);
        }
        return body;
    }

    /** An uploaded, scanned ticket photo that nothing owns yet. */
    private UUID photo(Member member) throws Exception {
        JsonNode begun = fixtures.read(perform(post("/api/v1/uploads"), member,
                Map.of("purpose", "TICKET_PHOTO", "contentType", "image/png", "size", PNG.length))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        UUID fileId = UUID.fromString(begun.get("fileId").asString());
        mockMvc.perform(put(URI.create(begun.get("upload").get("url").asString())).contentType(MediaType.IMAGE_PNG)
                .content(PNG)).andExpect(status().isNoContent());
        perform(post("/api/v1/uploads/{id}/complete", fileId), member).andExpect(jsonPath("$.status").value("AVAILABLE"));
        return fileId;
    }

    private UUID unit(UUID tenant, Member occupant) {
        UUID unit = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> {
            jdbcTemplate.update("insert into society_unit (id, tenant_id, unit_label, wing, floor_label)"
                    + " values (?, ?, ?, 'North', '2')", unit, tenant, "Flat " + unit);
            return jdbcTemplate.update("insert into unit_occupancy (id, tenant_id, unit_id, membership_id, relationship)"
                    + " values (?, ?, ?, ?, 'TENANT')", UUID.randomUUID(), tenant, unit, occupant.membershipId());
        });
        return unit;
    }

    private UUID id(String json) {
        return UUID.fromString(fixtures.read(json).get("id").asString());
    }

    private static void refused(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member, Object body) throws Exception {
        return mockMvc.perform(request.with(fixtures.as(member)).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(body)));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
