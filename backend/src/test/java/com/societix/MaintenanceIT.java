package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.assets.internal.Maintenance;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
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

/** SOC-261 planned maintenance schedules. Dates are worked out from the society's own "today". */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class MaintenanceIT {

    private static final String SCHEDULES = "/api/v1/maintenance-schedules";
    private static final String SCHEDULE = SCHEDULES + "/{id}";
    private static final String TASKS = "/api/v1/maintenance-tasks";
    private static final String TASK = TASKS + "/{id}";
    private static final String COMPLETE = TASK + "/complete";
    private static final String SKIP = TASK + "/skip";
    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final String SECRETARY = "SECRETARY";
    private static final String DAILY = "FREQ=DAILY";
    private static final String ITEMS = "$.items.length()";
    private static final String STATUS = "$.status";
    private static final String REPLAYED = "Idempotent-Replayed";
    private static final String JOB_KIND = "assets.maintenance-tasks";
    private static final String NOT_GRANTED = "42501";
    private static final String ALL = "true";
    private static final String TASK_TABLE = "maintenance_task";

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    /** The schema owner, to stand in for time passing: it moves a due date or removes a row. */
    private final JdbcTemplate schemaOwner;
    private final Maintenance maintenance;
    private final DueWorkJob job;

    @Autowired
    MaintenanceIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                  JsonMapper jsonMapper, PlatformTransactionManager transactionManager, Flyway flyway,
                  Maintenance maintenance, List<DueWorkJob> jobs) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.maintenance = maintenance;
        this.job = jobs.stream().filter(candidate -> candidate.jobKey().equals(JOB_KIND)).findFirst().orElseThrow();
    }

    /** A society with a lift, a facility manager to do the work and a Secretary to set it up. */
    private record Site(UUID tenant, Member secretary, Member manager, UUID asset, LocalDate today) {}

    // Acceptance: POST /api/v1/maintenance-schedules creates a schedule and
    // GET /api/v1/maintenance-tasks?status&from&to lists tasks. Mandatory idempotency for the create.
    @Test
    void aScheduleIsCreatedAndItsTasksAreListedByStatusAndDueDate() throws Exception {
        Site site = site();
        Member auditor = fixtures.member(site.tenant(), "AUDITOR");
        Member owner = fixtures.member(site.tenant(), "OWNER");
        String key = newKey();
        Map<String, Object> monthly = schedule(site, "freq=daily;interval=1", 2);

        UUID schedule = id(send(post(SCHEDULES), site.manager(), key, monthly)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rrule").value("FREQ=DAILY;INTERVAL=1"))
                .andExpect(jsonPath("$.timezone").value(ZONE.getId()))
                .andExpect(jsonPath("$.startsOn").value(site.today().toString()))
                .andExpect(jsonPath("$.version").value(0)));
        send(post(SCHEDULES), site.manager(), key, monthly)
                .andExpect(header().string(REPLAYED, ALL))
                .andExpect(jsonPath("$.id").value(schedule.toString()));
        assertThat(fixtures.count(site.tenant(), "maintenance_schedule", ALL)).isEqualTo(1);

        // Today and the two days of the reminder window are written at once.
        perform(get(TASKS), auditor)
                .andExpect(jsonPath(ITEMS).value(3))
                .andExpect(jsonPath("$.items[0].status").value("DUE"))
                .andExpect(jsonPath("$.items[0].dueOn").value(site.today().toString()))
                .andExpect(jsonPath("$.items[1].status").value("SCHEDULED"))
                .andExpect(jsonPath("$.items[0].assetId").value(site.asset().toString()));
        perform(get(TASKS + "?status=SCHEDULED"), auditor).andExpect(jsonPath(ITEMS).value(2));
        perform(get(TASKS + "?status=DONE"), auditor).andExpect(jsonPath(ITEMS).value(0));
        perform(get(TASKS + "?from={from}&to={to}", site.today().plusDays(1), site.today().plusDays(1)), auditor)
                .andExpect(jsonPath(ITEMS).value(1));
        String firstPage = perform(get(TASKS + "?limit=2"), auditor)
                .andExpect(jsonPath(ITEMS).value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty()).andReturn().getResponse().getContentAsString();
        perform(get(TASKS + "?limit=2&cursor=" + fixtures.read(firstPage).get("nextCursor").asString()), auditor)
                .andExpect(jsonPath(ITEMS).value(1))
                .andExpect(jsonPath("$.items[0].dueOn").value(site.today().plusDays(2).toString()));
        perform(get(TASKS + "?cursor=nonsense"), auditor).andExpect(status().isBadRequest());

        perform(get(TASKS), owner).andExpect(status().isForbidden());
        send(post(SCHEDULES), auditor, newKey(), monthly).andExpect(status().isForbidden());
        perform(get(SCHEDULES + "?assetId=" + site.asset()), auditor).andExpect(jsonPath(ITEMS).value(1));
    }

    @Test
    void aScheduleNeedsAUsableRuleAssetAndAssignee() throws Exception {
        Site site = site();
        for (String rule : List.of("FREQ=HOURLY", "every month", "FREQ=DAILY;COUNT=3")) {
            send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, rule, 0)).andExpect(status().isBadRequest());
        }
        send(post(SCHEDULES), site.secretary(), newKey(), with(schedule(site, DAILY, 0), "assigneeId", UUID.randomUUID()))
                .andExpect(status().isBadRequest());
        send(post(SCHEDULES), site.secretary(), newKey(), with(schedule(site, DAILY, 0), "assetId", UUID.randomUUID()))
                .andExpect(status().isBadRequest());
        send(post(SCHEDULES), site.secretary(), newKey(), with(schedule(site, DAILY, 0), "checklist", List.of()))
                .andExpect(status().isBadRequest());
        send(post(SCHEDULES), site.secretary(), newKey(), with(schedule(site, DAILY, 0), "reminderDaysBefore", 90))
                .andExpect(status().isBadRequest());
        // A retired asset is no longer serviced.
        perform(post("/api/v1/assets/{id}/retire", site.asset()), site.secretary()).andExpect(status().isOk());
        send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 0)).andExpect(status().isBadRequest());
        assertThat(fixtures.count(site.tenant(), "maintenance_schedule", ALL)).isZero();
    }

    // Acceptance: re-running the scheduler creates no second task for the same (schedule, due date).
    @Test
    void runningTheSchedulerAgainWritesNoSecondTask() throws Exception {
        Site site = site();
        UUID schedule = id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 2)));
        assertThat(tasks(site)).isEqualTo(3);

        // The day's run finds every task already written.
        job.runDueWork();
        job.runDueWork();
        assertThat(tasks(site)).isEqualTo(3);
        assertThat(fixtures.count(site.tenant(), "job_run", "job_kind = ? and status = 'SUCCEEDED'", JOB_KIND))
                .isEqualTo(1);

        // A new day: one task is missing and the day has not been claimed. The job writes it, once.
        schemaOwner.update("delete from maintenance_task where tenant_id = ? and due_on = ?", site.tenant(),
                site.today().plusDays(2));
        schemaOwner.update("delete from job_run where tenant_id = ? and job_kind = ?", site.tenant(), JOB_KIND);
        job.runDueWork();
        assertThat(tasks(site)).isEqualTo(3);
        job.runDueWork();
        int writtenAgain = fixtures.inTenant(site.tenant(), () -> maintenance.writeDueTasks(site.tenant()));
        assertThat(writtenAgain).isZero();
        assertThat(tasks(site)).isEqualTo(3);

        // The database refuses a second task for the same schedule and date, whatever the code does.
        assertSqlState("23505", () -> fixtures.inTenant(site.tenant(), () -> jdbcTemplate.update(
                "insert into maintenance_task (tenant_id, id, schedule_id, schedule_version, assignee_kind, assignee_id,"
                        + " checklist, due_on) values (?, ?, ?, 0, 'MEMBER', ?, '[\"x\"]'::jsonb, ?)", site.tenant(),
                UUID.randomUUID(), schedule, site.manager().membershipId(), site.today())));
    }

    @Test
    void theDailyRunMovesATaskToOverdueAndReadsNeverLagBehind() throws Exception {
        Site site = site();
        id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 0)));
        UUID task = taskDueOn(site, site.today());
        // Yesterday's task that nobody did: a read already shows it overdue, before the job stores it.
        schemaOwner.update("update maintenance_task set due_on = ? where tenant_id = ? and id = ?",
                site.today().minusDays(1), site.tenant(), task);
        perform(get(TASK, task), site.manager()).andExpect(jsonPath(STATUS).value("OVERDUE"));
        assertThat(fixtures.count(site.tenant(), TASK_TABLE, "status = 'OVERDUE'")).isZero();

        job.runDueWork();
        assertThat(fixtures.count(site.tenant(), TASK_TABLE, "status = 'OVERDUE'")).isEqualTo(1);
        // The run also wrote today's task again, since yesterday's no longer holds today's date.
        perform(get(TASKS + "?status=DUE"), site.manager()).andExpect(jsonPath(ITEMS).value(1));
        // A task never goes back a step.
        assertSqlState("23514", () -> fixtures.inTenant(site.tenant(), () -> jdbcTemplate.update(
                "update maintenance_task set status = 'SCHEDULED' where id = ?", task)));
    }

    @Test
    void taskGenerationWaitsForScheduleEdits() throws Exception {
        Site site = site();
        UUID schedule = id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 0)));

        try (var executor = Executors.newSingleThreadExecutor()) {
            fixtures.inTenant(site.tenant(), () -> {
                jdbcTemplate.queryForObject("SELECT id FROM maintenance_schedule WHERE id = ? FOR NO KEY UPDATE",
                        UUID.class, schedule);
                var generation = executor.submit(() -> assertSqlState("55P03", () ->
                        fixtures.inTenant(site.tenant(), () -> {
                            jdbcTemplate.execute("SET LOCAL lock_timeout = '500ms'");
                            return maintenance.writeDueTasks(site.tenant());
                        })));
                assertThat(generation).succeedsWithin(Duration.ofSeconds(10));
                return null;
            });
        }

        assertThat(fixtures.inTenant(site.tenant(), () -> maintenance.writeDueTasks(site.tenant()))).isZero();
        assertThat(tasks(site)).isEqualTo(1);
    }

    // Acceptance: each task freezes its assignee and schedule version.
    @Test
    void aTaskKeepsTheAssigneeChecklistAndScheduleVersionItWasCreatedWith() throws Exception {
        Site site = site();
        UUID vendor = vendor(site.tenant());
        UUID schedule = id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 1)));
        UUID early = taskDueOn(site, site.today().plusDays(1));
        // The member assignee was told once for each task written.
        assertThat(fixtures.count(site.tenant(), "outbox", "event_type = 'notification.requested'")).isEqualTo(2);

        // The schedule moves to a vendor, with a longer checklist and a wider window.
        perform(patch(SCHEDULE, schedule).content(fixtures.json(Map.of("expectedVersion", 0, "assigneeKind", "VENDOR",
                "assigneeId", vendor, "checklist", List.of("Brakes", "Doors", "Alarm"), "reminderDaysBefore", 2))),
                site.secretary())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.assigneeKind").value("VENDOR"));
        perform(patch(SCHEDULE, schedule).content(fixtures.json(Map.of("expectedVersion", 0, "title", "Late"))),
                site.secretary())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));

        perform(get(TASK, early), site.manager())
                .andExpect(jsonPath("$.scheduleVersion").value(0))
                .andExpect(jsonPath("$.assigneeKind").value("MEMBER"))
                .andExpect(jsonPath("$.assigneeId").value(site.manager().membershipId().toString()))
                .andExpect(jsonPath("$.checklist.length()").value(2));
        perform(get(TASK, taskDueOn(site, site.today().plusDays(2))), site.manager())
                .andExpect(jsonPath("$.scheduleVersion").value(1))
                .andExpect(jsonPath("$.assigneeKind").value("VENDOR"))
                .andExpect(jsonPath("$.assigneeId").value(vendor.toString()))
                .andExpect(jsonPath("$.checklist.length()").value(3));
        // A vendor has no account, so nobody new was told.
        assertThat(fixtures.count(site.tenant(), "outbox", "event_type = 'notification.requested'")).isEqualTo(2);
        // The frozen columns cannot be written by the application at all.
        for (String column : List.of("schedule_version = 9", "assignee_id = gen_random_uuid()", "checklist = '[]'::jsonb",
                "due_on = current_date")) {
            assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(site.tenant(), () -> jdbcTemplate.update(
                    "update maintenance_task set " + column + " where id = ?", early)));
        }

        // Switching the schedule off cancels what is not yet due and leaves today's task to be done.
        perform(patch(SCHEDULE, schedule).content(fixtures.json(Map.of("expectedVersion", 1, "active", false))),
                site.secretary()).andExpect(jsonPath("$.active").value(false));
        perform(get(TASKS + "?status=CANCELLED"), site.manager()).andExpect(jsonPath(ITEMS).value(2));
        perform(get(TASKS + "?status=DUE"), site.manager()).andExpect(jsonPath(ITEMS).value(1));
    }

    // Acceptance: POST /api/v1/maintenance-tasks/{id}/complete records checklist results and the actor;
    // a failed item can raise a helpdesk ticket. Mandatory idempotency for the command.
    @Test
    void completingATaskRecordsEachResultAndTheActorAndAFailedItemRaisesATicket() throws Exception {
        Site site = site();
        id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 1)));
        UUID task = taskDueOn(site, site.today());
        Map<String, Object> found = Map.of("results", List.of(Map.of("outcome", "PASS"),
                Map.of("outcome", "FAIL", "note", "Door sensor does not stop the door")), "remarks", "Vendor informed",
                "raiseTicket", true);
        String key = newKey();

        JsonNode done = json(send(post(COMPLETE, task), site.manager(), key, found)
                .andExpect(status().isOk())
                .andExpect(jsonPath(STATUS).value("DONE"))
                .andExpect(jsonPath("$.completedBy").value(site.manager().membershipId().toString()))
                .andExpect(jsonPath("$.completedAt").isNotEmpty())
                .andExpect(jsonPath("$.checklistResult[0].item").value("Brakes"))
                .andExpect(jsonPath("$.checklistResult[0].outcome").value("PASS"))
                .andExpect(jsonPath("$.checklistResult[1].outcome").value("FAIL"))
                .andExpect(jsonPath("$.checklistResult[1].note").value("Door sensor does not stop the door"))
                .andExpect(jsonPath("$.remarks").value("Vendor informed")));
        UUID ticket = UUID.fromString(done.get("ticketId").asString());
        // A retry returns the same answer and raises no second ticket; a new attempt is refused.
        send(post(COMPLETE, task), site.manager(), key, found)
                .andExpect(header().string(REPLAYED, ALL))
                .andExpect(jsonPath("$.ticketId").value(ticket.toString()));
        send(post(COMPLETE, task), site.manager(), newKey(), found).andExpect(status().isConflict());
        assertThat(fixtures.count(site.tenant(), "ticket", ALL)).isEqualTo(1);
        perform(get("/api/v1/tickets/{id}", ticket), site.secretary())
                .andExpect(jsonPath("$.category").value("MAINTENANCE"))
                .andExpect(jsonPath("$.title").value("Maintenance check failed: Lift service"))
                .andExpect(jsonPath("$.description").value(org.hamcrest.Matchers.containsString(
                        "- Doors: Door sensor does not stop the door")));
        // A finished task is final in the database too.
        assertSqlState("23514", () -> fixtures.inTenant(site.tenant(), () -> jdbcTemplate.update(
                "update maintenance_task set remarks = 'Changed' where id = ?", task)));
    }

    @Test
    void aCompletionMustMatchTheChecklistAndATaskCanBeSkippedWithAReason() throws Exception {
        Site site = site();
        id(send(post(SCHEDULES), site.secretary(), newKey(), schedule(site, DAILY, 1)));
        UUID today = taskDueOn(site, site.today());
        UUID tomorrow = taskDueOn(site, site.today().plusDays(1));
        List<Map<String, String>> passes = List.of(Map.of("outcome", "PASS"), Map.of("outcome", "NOT_APPLICABLE"));

        send(post(COMPLETE, today), site.manager(), newKey(), Map.of("results", List.of(Map.of("outcome", "PASS"))))
                .andExpect(status().isBadRequest());
        send(post(COMPLETE, today), site.manager(), newKey(), Map.of("results", passes, "raiseTicket", true))
                .andExpect(status().isBadRequest());
        send(post(COMPLETE, today), fixtures.member(site.tenant(), "AUDITOR"), newKey(), Map.of("results", passes))
                .andExpect(status().isForbidden());
        perform(post(COMPLETE, today).content(fixtures.json(Map.of("results", passes))), site.manager())
                .andExpect(status().isBadRequest());
        send(post(COMPLETE, today), site.manager(), newKey(), Map.of("results", passes))
                .andExpect(jsonPath(STATUS).value("DONE"))
                .andExpect(jsonPath("$.ticketId").isEmpty());
        assertThat(fixtures.count(site.tenant(), "ticket", ALL)).isZero();

        send(post(SKIP, tomorrow), site.manager(), newKey(), Map.of("remarks", " ")).andExpect(status().isBadRequest());
        send(post(SKIP, tomorrow), site.manager(), newKey(), Map.of("remarks", "Lift is being replaced"))
                .andExpect(jsonPath(STATUS).value("SKIPPED"))
                .andExpect(jsonPath("$.completedBy").value(site.manager().membershipId().toString()))
                .andExpect(jsonPath("$.checklistResult").isEmpty());
        send(post(COMPLETE, tomorrow), site.manager(), newKey(), Map.of("results", passes)).andExpect(status().isConflict());
        perform(get(TASK, UUID.randomUUID()), site.manager()).andExpect(status().isNotFound());
    }

    // Mandatory tenancy isolation: society A cannot read or write society B's schedules and tasks.
    @Test
    void anotherSocietyCannotReadOrWriteMaintenance() throws Exception {
        Site a = site();
        Site b = site();
        UUID scheduleA = id(send(post(SCHEDULES), a.secretary(), newKey(), schedule(a, DAILY, 0)));
        UUID taskA = taskDueOn(a, a.today());
        Map<String, Object> results = Map.of("results", List.of(Map.of("outcome", "PASS"), Map.of("outcome", "PASS")));

        perform(get(SCHEDULES), b.secretary()).andExpect(jsonPath(ITEMS).value(0));
        perform(get(TASKS), b.secretary()).andExpect(jsonPath(ITEMS).value(0));
        perform(get(SCHEDULE, scheduleA), b.secretary()).andExpect(status().isNotFound());
        perform(get(TASK, taskA), b.secretary()).andExpect(status().isNotFound());
        send(post(COMPLETE, taskA), b.secretary(), newKey(), results).andExpect(status().isNotFound());
        send(post(SKIP, taskA), b.secretary(), newKey(), Map.of("remarks", "Not ours")).andExpect(status().isNotFound());
        perform(patch(SCHEDULE, scheduleA).content(fixtures.json(Map.of("expectedVersion", 0, "active", false))),
                b.secretary()).andExpect(status().isNotFound());
        // Society B cannot schedule work on A's asset or give it to A's member.
        send(post(SCHEDULES), b.secretary(), newKey(), with(schedule(b, DAILY, 0), "assetId", a.asset()))
                .andExpect(status().isBadRequest());
        send(post(SCHEDULES), b.secretary(), newKey(), with(schedule(b, DAILY, 0), "assigneeId",
                a.manager().membershipId())).andExpect(status().isBadRequest());

        for (String table : List.of("maintenance_schedule", TASK_TABLE)) {
            assertThat(fixtures.count(a.tenant(), table, ALL)).as(table).isEqualTo(1);
            assertThat(fixtures.count(b.tenant(), table, ALL)).as(table).isZero();
            assertThat(fixtures.count(null, table, ALL)).as(table).isZero();
            assertThat(fixtures.count("not-a-society", table, ALL)).as(table).isZero();
        }
        int taken = fixtures.inTenant(b.tenant(), () -> jdbcTemplate.update(
                "update maintenance_task set status = 'CANCELLED' where id = ?", taskA));
        assertThat(taken).isZero();
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(b.tenant(), () -> jdbcTemplate.update(
                "insert into maintenance_task (tenant_id, id, schedule_id, schedule_version, assignee_kind, assignee_id,"
                        + " checklist, due_on) values (?, ?, ?, 0, 'MEMBER', ?, '[\"x\"]'::jsonb, current_date + 9)",
                a.tenant(), UUID.randomUUID(), scheduleA, a.manager().membershipId())));
        assertSqlState(NOT_GRANTED, () -> fixtures.inTenant(a.tenant(), () -> jdbcTemplate.update(
                "delete from maintenance_task where id = ?", taskA)));
    }

    private Site site() throws Exception {
        UUID tenant = fixtures.society(ZONE.getId());
        Member secretary = fixtures.member(tenant, SECRETARY);
        Member manager = fixtures.member(tenant, "FACILITY_MANAGER");
        UUID category = id(send(post("/api/v1/asset-categories"), secretary, newKey(), Map.of("name", "Lifts")));
        UUID asset = id(send(post("/api/v1/assets"), secretary, newKey(), Map.of("categoryId", category, "name",
                "Lift A")));
        return new Site(tenant, secretary, manager, asset, LocalDate.now(ZONE));
    }

    /** A two-item schedule for the site's lift, done by its facility manager. */
    private static Map<String, Object> schedule(Site site, String rule, int reminderDaysBefore) {
        Map<String, Object> schedule = new HashMap<>();
        schedule.put("assetId", site.asset());
        schedule.put("title", "Lift service");
        schedule.put("rrule", rule);
        schedule.put("checklist", List.of("Brakes", "Doors"));
        schedule.put("assigneeKind", "MEMBER");
        schedule.put("assigneeId", site.manager().membershipId());
        schedule.put("reminderDaysBefore", reminderDaysBefore);
        return schedule;
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        body.put(field, value);
        return body;
    }

    private int tasks(Site site) {
        return fixtures.count(site.tenant(), TASK_TABLE, ALL);
    }

    private UUID taskDueOn(Site site, LocalDate due) {
        return fixtures.inTenant(site.tenant(), () -> jdbcTemplate.queryForObject(
                "select id from maintenance_task where due_on = ?", UUID.class, due));
    }

    private UUID vendor(UUID tenant) {
        UUID vendor = UUID.randomUUID();
        fixtures.inTenant(tenant, () -> jdbcTemplate.update("insert into vendor (id, tenant_id, legal_name, display_name,"
                + " category) values (?, ?, 'Up Lifts Pvt Ltd', 'Up Lifts', 'MAINTENANCE')", vendor, tenant));
        return vendor;
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Member member, String key, Object body)
            throws Exception {
        return perform(request.header("Idempotency-Key", key).content(fixtures.json(body)), member);
    }

    private JsonNode json(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private UUID id(ResultActions result) throws Exception {
        return UUID.fromString(json(result).get("id").asString());
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).with(fixtures.as(member)));
    }

    private static void assertSqlState(String state, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(SQLException.class)
                .rootCause().extracting(cause -> ((SQLException) cause).getSQLState()).isEqualTo(state);
    }
}
