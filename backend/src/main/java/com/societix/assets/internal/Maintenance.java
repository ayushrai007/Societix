package com.societix.assets.internal;

import com.societix.helpdesk.raising.TicketRaising;
import com.societix.platform.BadRequestException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.notification.DeepLink;
import com.societix.platform.notification.NotificationChannel;
import com.societix.platform.notification.NotificationRequest;
import com.societix.platform.notification.NotificationService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Planned maintenance (SOC-261). A schedule says how often an asset is serviced. One task is written
 * for each date the schedule falls on, a few days ahead, and keeps the assignee, checklist and
 * schedule version of that moment. A task is completed with a result for each checklist item, or
 * skipped. Nothing is deleted.
 */
@Service
public class Maintenance {

    /** A date the job missed is still written as a task for this many days. */
    static final int CATCH_UP_DAYS = 7;

    /**
     * What an open task is today, in its schedule's time zone, whatever the stored status says. The
     * daily job stores the same value, so a task is never shown a day behind.
     */
    private static final String STATUS_TODAY = """
            CASE WHEN t.status NOT IN ('SCHEDULED', 'DUE', 'OVERDUE') THEN t.status
                 WHEN t.due_on > (now() AT TIME ZONE s.timezone)::date THEN 'SCHEDULED'
                 WHEN t.due_on = (now() AT TIME ZONE s.timezone)::date THEN 'DUE'
                 ELSE 'OVERDUE' END""";
    private static final String SELECT_SCHEDULE = """
            SELECT id, asset_id, title, rrule, timezone, starts_on, checklist::text AS checklist, assignee_kind,
                assignee_id, reminder_days_before, version, active, created_at
            FROM maintenance_schedule WHERE tenant_id = ?
            """;
    private static final String SCHEDULE_BY_ID = SELECT_SCHEDULE + " AND id = ?";
    private static final String SCHEDULE_BY_ID_LOCKED = SCHEDULE_BY_ID + " FOR UPDATE";
    private static final String SELECT_TASK = "SELECT t.id, t.schedule_id, t.schedule_version, s.asset_id, s.title,"
            + " t.assignee_kind, t.assignee_id, t.checklist::text AS checklist, t.due_on, " + STATUS_TODAY
            + " AS status, t.completed_at, t.completed_by, t.checklist_result::text AS checklist_result, t.remarks,"
            + " t.ticket_id FROM maintenance_task t JOIN maintenance_schedule s"
            + " ON s.tenant_id = t.tenant_id AND s.id = t.schedule_id WHERE t.tenant_id = ?";
    private static final String TASK_BY_ID = SELECT_TASK + " AND t.id = ?";
    private static final String TASK_BY_ID_LOCKED = TASK_BY_ID + " FOR UPDATE OF t";
    private static final String LIST_TASKS = SELECT_TASK + " AND (CAST(? AS text) IS NULL OR " + STATUS_TODAY + " = ?)"
            + """
                 AND (CAST(? AS date) IS NULL OR t.due_on >= CAST(? AS date))
                AND (CAST(? AS date) IS NULL OR t.due_on <= CAST(? AS date))
                AND (CAST(? AS uuid) IS NULL OR s.asset_id = ?)
                AND (CAST(? AS date) IS NULL OR (t.due_on, t.id) > (CAST(? AS date), CAST(? AS uuid)))
            ORDER BY t.due_on, t.id LIMIT ?
            """;
    private static final String INSERT_SCHEDULE = """
            INSERT INTO maintenance_schedule (tenant_id, id, asset_id, title, rrule, timezone, starts_on, checklist,
                assignee_kind, assignee_id, reminder_days_before, created_by)
            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS date), CAST(? AS jsonb), ?, ?, ?, ?)
            """;
    private static final String UPDATE_SCHEDULE = """
            UPDATE maintenance_schedule SET title = ?, rrule = ?, checklist = CAST(? AS jsonb), assignee_kind = ?,
                assignee_id = ?, reminder_days_before = ?, active = ?, version = version + 1
            WHERE tenant_id = ? AND id = ?
            """;
    /** Adds nothing when the schedule already has a task for the date: the unique constraint decides. */
    private static final String INSERT_TASK = """
            INSERT INTO maintenance_task (tenant_id, id, schedule_id, schedule_version, assignee_kind, assignee_id,
                checklist, due_on, status)
            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS date), ?)
            ON CONFLICT (tenant_id, schedule_id, due_on) DO NOTHING
            """;
    private static final String ADVANCE_TASKS = "UPDATE maintenance_task t SET status = " + STATUS_TODAY
            + " FROM maintenance_schedule s WHERE s.tenant_id = t.tenant_id AND s.id = t.schedule_id"
            + " AND t.tenant_id = ? AND t.status IN ('SCHEDULED', 'DUE', 'OVERDUE') AND t.status <> " + STATUS_TODAY;
    private static final String FINISH_TASK = """
            UPDATE maintenance_task SET status = ?, completed_at = clock_timestamp(), completed_by = ?,
                checklist_result = CAST(? AS jsonb), remarks = ?, ticket_id = ?
            WHERE tenant_id = ? AND id = ?
            """;
    private static final TypeReference<List<String>> TEXTS = new TypeReference<>() {};
    private static final TypeReference<List<ItemResult>> RESULTS = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final TenantSql tenantSql;
    private final MembershipAccess memberships;
    private final NotificationService notifications;
    private final TicketRaising tickets;
    private final JsonMapper json;
    private final Clock clock = Clock.systemUTC();
    private final RowMapper<Schedule> scheduleRow = this::schedule;
    private final RowMapper<Task> taskRow = this::task;

    Maintenance(JdbcTemplate jdbc, TenantSql tenantSql, MembershipAccess memberships,
                NotificationService notifications, TicketRaising tickets, JsonMapper json) {
        this.jdbc = jdbc;
        this.tenantSql = tenantSql;
        this.memberships = memberships;
        this.notifications = notifications;
        this.tickets = tickets;
        this.json = json;
    }

    public enum AssigneeKind { MEMBER, VENDOR }

    public enum TaskStatus { SCHEDULED, DUE, OVERDUE, DONE, CANCELLED, SKIPPED }

    public enum Outcome { PASS, FAIL, NOT_APPLICABLE }

    /** {@code assigneeId} is a society membership for MEMBER and a vendor for VENDOR. */
    public record Schedule(UUID id, UUID assetId, String title, String rrule, String timezone, LocalDate startsOn,
                           List<String> checklist, AssigneeKind assigneeKind, UUID assigneeId,
                           int reminderDaysBefore, long version, boolean active, Instant createdAt) {}

    /** The fields of a schedule a caller sets. In a change, a null field keeps its value. */
    public record ScheduleDetails(UUID assetId, String title, String rrule, LocalDate startsOn,
                                  List<String> checklist, AssigneeKind assigneeKind, UUID assigneeId,
                                  Integer reminderDaysBefore, Boolean active) {}

    /**
     * One service of an asset. {@code scheduleVersion}, the assignee and {@code checklist} are those of
     * the schedule when the task was created and never change.
     */
    public record Task(UUID id, UUID scheduleId, long scheduleVersion, UUID assetId, String title,
                       AssigneeKind assigneeKind, UUID assigneeId, List<String> checklist, LocalDate dueOn,
                       TaskStatus status, Instant completedAt, UUID completedBy, List<ItemResult> checklistResult,
                       String remarks, UUID ticketId) {}

    /** What was found for one checklist item. */
    public record ItemResult(String item, Outcome outcome, String note) {}

    @Transactional(readOnly = true)
    public List<Schedule> schedules(UUID tenant, UUID asset, Boolean active) {
        tenantSql.setTenant(tenant);
        return jdbc.query(SELECT_SCHEDULE + " AND (CAST(? AS uuid) IS NULL OR asset_id = ?)"
                + " AND (CAST(? AS boolean) IS NULL OR active = ?) ORDER BY lower(title), id", scheduleRow, tenant,
                asset, asset, active, active);
    }

    @Transactional(readOnly = true)
    public Schedule schedule(UUID tenant, UUID schedule) {
        tenantSql.setTenant(tenant);
        return findSchedule(tenant, schedule, false);
    }

    /** Creates a schedule and writes the tasks that are already inside its reminder window. */
    @Transactional
    public Schedule createSchedule(UUID tenant, UUID identity, ScheduleDetails details) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        // Shared with retire, which locks the row: an asset retired first is refused here.
        if (jdbc.queryForList("SELECT id FROM asset WHERE tenant_id = ? AND id = ? AND status <> 'RETIRED' FOR SHARE",
                UUID.class, tenant, details.assetId()).isEmpty()) {
            throw invalid("assetId must be an asset of this society that is not retired");
        }
        requireAssignee(tenant, details.assigneeKind(), details.assigneeId());
        String timezone = jdbc.query("SELECT timezone FROM society WHERE id = ?", (rs, row) -> rs.getString(1), tenant)
                .getFirst();
        LocalDate startsOn = details.startsOn() == null ? LocalDate.now(clock.withZone(ZoneId.of(timezone)))
                : details.startsOn();
        UUID id = UUID.randomUUID();
        jdbc.update(INSERT_SCHEDULE, tenant, id, details.assetId(), details.title().strip(), rule(details.rrule()),
                timezone, startsOn, checklist(details.checklist()), details.assigneeKind().name(),
                details.assigneeId(), details.reminderDaysBefore() == null ? 0 : details.reminderDaysBefore(), member);
        Schedule created = findSchedule(tenant, id, false);
        writeTasks(tenant, created);
        return created;
    }

    /**
     * Changes a schedule at {@code expectedVersion}. Tasks that already exist keep what they were
     * created with. Switching a schedule off cancels its tasks that are not yet due.
     */
    @Transactional
    public Schedule updateSchedule(UUID tenant, UUID identity, UUID schedule, long expectedVersion,
                                   ScheduleDetails changes) {
        tenantSql.setTenant(tenant);
        member(tenant, identity);
        Schedule current = findSchedule(tenant, schedule, true);
        if (current.version() != expectedVersion) {
            throw new StaleVersionException("maintenance schedule", current.version());
        }
        if ((changes.assigneeKind() == null) != (changes.assigneeId() == null)) {
            throw invalid("assigneeKind and assigneeId are changed together");
        }
        AssigneeKind kind = changes.assigneeKind() == null ? current.assigneeKind() : changes.assigneeKind();
        UUID assignee = changes.assigneeId() == null ? current.assigneeId() : changes.assigneeId();
        if (kind != current.assigneeKind() || !assignee.equals(current.assigneeId())) {
            requireAssignee(tenant, kind, assignee);
        }
        boolean active = changes.active() == null ? current.active() : changes.active();
        jdbc.update(UPDATE_SCHEDULE, changes.title() == null ? current.title() : changes.title().strip(),
                changes.rrule() == null ? current.rrule() : rule(changes.rrule()),
                checklist(changes.checklist() == null ? current.checklist() : changes.checklist()), kind.name(),
                assignee, changes.reminderDaysBefore() == null ? current.reminderDaysBefore()
                        : changes.reminderDaysBefore(), active, tenant, schedule);
        Schedule updated = findSchedule(tenant, schedule, false);
        if (active) {
            writeTasks(tenant, updated);
        } else {
            jdbc.update("UPDATE maintenance_task t SET status = 'CANCELLED' FROM maintenance_schedule s"
                    + " WHERE s.tenant_id = t.tenant_id AND s.id = t.schedule_id AND t.tenant_id = ?"
                    + " AND t.schedule_id = ? AND " + STATUS_TODAY + " = 'SCHEDULED'", tenant, schedule);
        }
        return updated;
    }

    /** Tasks in due-date order. {@code status} is what the task is today, not when the job last ran. */
    @Transactional(readOnly = true)
    public CursorPage<Task> tasks(UUID tenant, TaskStatus status, LocalDate from, LocalDate to, UUID asset,
                                  String cursorKey, int limit) {
        tenantSql.setTenant(tenant);
        LocalDate afterDate = null;
        String afterId = null;
        if (cursorKey != null) {
            // The key is the last item's due date and id, so tasks due on one day page in a fixed order.
            int split = cursorKey.indexOf('|');
            try {
                afterDate = LocalDate.parse(cursorKey.substring(0, Math.max(split, 0)));
                afterId = UUID.fromString(cursorKey.substring(split + 1)).toString();
            } catch (DateTimeParseException | IllegalArgumentException _) {
                throw Cursors.invalidCursor();
            }
        }
        String state = status == null ? null : status.name();
        return CursorPage.of(jdbc.query(LIST_TASKS, taskRow, tenant, state, state, from, from, to, to, asset, asset,
                afterDate, afterDate, afterId, limit + 1), limit, task -> task.dueOn() + "|" + task.id());
    }

    @Transactional(readOnly = true)
    public Task task(UUID tenant, UUID task) {
        tenantSql.setTenant(tenant);
        return findTask(tenant, task, false);
    }

    /**
     * Records the result of each checklist item, in checklist order, and who did it. With
     * {@code raiseTicket}, one helpdesk ticket is raised listing the failed items.
     */
    @Transactional
    public Task complete(UUID tenant, UUID identity, UUID task, List<ItemResult> results, String remarks,
                         boolean raiseTicket) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        Task current = openTask(tenant, task);
        if (results.size() != current.checklist().size()) {
            throw invalid("results must have one entry for each of the " + current.checklist().size()
                    + " checklist items, in checklist order");
        }
        List<ItemResult> recorded = new ArrayList<>();
        for (int item = 0; item < results.size(); item++) {
            recorded.add(new ItemResult(current.checklist().get(item), results.get(item).outcome(),
                    text(results.get(item).note())));
        }
        List<ItemResult> failed = recorded.stream().filter(result -> result.outcome() == Outcome.FAIL).toList();
        if (raiseTicket && failed.isEmpty()) {
            throw invalid("raiseTicket needs at least one FAIL result");
        }
        UUID ticket = raiseTicket ? tickets.raiseMaintenanceTicket(tenant, identity,
                abbreviate("Maintenance check failed: " + current.title(), 200), failures(current, failed)) : null;
        jdbc.update(FINISH_TASK, TaskStatus.DONE.name(), member, json.writeValueAsString(recorded), text(remarks),
                ticket, tenant, task);
        return findTask(tenant, task, false);
    }

    /** Records that a service was deliberately not done, with the reason and who decided. */
    @Transactional
    public Task skip(UUID tenant, UUID identity, UUID task, String remarks) {
        tenantSql.setTenant(tenant);
        UUID member = member(tenant, identity);
        openTask(tenant, task);
        jdbc.update(FINISH_TASK, TaskStatus.SKIPPED.name(), member, null, remarks.strip(), null, tenant, task);
        return findTask(tenant, task, false);
    }

    /** Whether the society has any schedule in use, so the daily job can pass over the others. */
    @Transactional(readOnly = true)
    public boolean hasActiveSchedules(UUID tenant) {
        tenantSql.setTenant(tenant);
        return !jdbc.queryForList("SELECT id FROM maintenance_schedule WHERE tenant_id = ? AND active LIMIT 1",
                UUID.class, tenant).isEmpty();
    }

    /**
     * The daily job's work for one society, in the job's transaction: writes the tasks that have
     * entered their reminder window and moves open tasks to DUE or OVERDUE. Running it again changes
     * nothing. Returns how many tasks it wrote.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int writeDueTasks(UUID tenant) {
        tenantSql.setTenant(tenant);
        int written = 0;
        // Lock the schedules in the same transaction as task creation so edits and deactivation serialize.
        // A retired asset is no longer serviced.
        for (Schedule schedule : jdbc.query(SELECT_SCHEDULE + " AND active AND EXISTS (SELECT 1 FROM asset a"
                + " WHERE a.tenant_id = maintenance_schedule.tenant_id AND a.id = maintenance_schedule.asset_id"
                + " AND a.status <> 'RETIRED') ORDER BY id FOR NO KEY UPDATE OF maintenance_schedule", scheduleRow, tenant)) {
            written += writeTasks(tenant, schedule);
        }
        jdbc.update(ADVANCE_TASKS, tenant);
        return written;
    }

    /**
     * Writes a task for each date the schedule falls on from a week ago (but not before the schedule
     * existed) to the end of its reminder window. A date that already has a task is left alone.
     */
    private int writeTasks(UUID tenant, Schedule schedule) {
        ZoneId zone = ZoneId.of(schedule.timezone());
        LocalDate today = LocalDate.now(clock.withZone(zone));
        LocalDate created = LocalDate.ofInstant(schedule.createdAt(), zone);
        LocalDate from = today.minusDays(CATCH_UP_DAYS).isBefore(created) ? created : today.minusDays(CATCH_UP_DAYS);
        int written = 0;
        for (LocalDate due : Recurrence.parse(schedule.rrule()).occurrences(schedule.startsOn(), from,
                today.plusDays(schedule.reminderDaysBefore()))) {
            UUID id = UUID.randomUUID();
            TaskStatus status = statusOn(due, today);
            if (jdbc.update(INSERT_TASK, tenant, id, schedule.id(), schedule.version(), schedule.assigneeKind().name(),
                    schedule.assigneeId(), checklist(schedule.checklist()), due, status.name()) == 1) {
                written++;
                tellAssignee(tenant, schedule, id, due);
            }
        }
        return written;
    }

    private static TaskStatus statusOn(LocalDate due, LocalDate today) {
        if (due.isAfter(today)) {
            return TaskStatus.SCHEDULED;
        }
        return due.equals(today) ? TaskStatus.DUE : TaskStatus.OVERDUE;
    }

    /** A member assignee gets one in-app notification when the task is written. A vendor has no account. */
    private void tellAssignee(UUID tenant, Schedule schedule, UUID task, LocalDate due) {
        if (schedule.assigneeKind() != AssigneeKind.MEMBER) {
            return;
        }
        jdbc.queryForList("SELECT identity_id FROM society_membership WHERE tenant_id = ? AND id = ?"
                + " AND status = 'APPROVED'", UUID.class, tenant, schedule.assigneeId()).forEach(identity ->
                notifications.notifyResident(new NotificationRequest(tenant, identity, NotificationChannel.IN_APP,
                        "Maintenance due", schedule.title() + " is due on " + due + ".",
                        new DeepLink("maintenance_task", task))));
    }

    private void requireAssignee(UUID tenant, AssigneeKind kind, UUID assignee) {
        boolean found = !jdbc.queryForList(kind == AssigneeKind.MEMBER
                ? "SELECT id FROM society_membership WHERE tenant_id = ? AND id = ? AND status = 'APPROVED'"
                : "SELECT id FROM vendor WHERE tenant_id = ? AND id = ? AND status = 'ACTIVE'", UUID.class, tenant,
                assignee).isEmpty();
        if (!found) {
            throw invalid(kind == AssigneeKind.MEMBER ? "assigneeId must be an approved member of this society"
                    : "assigneeId must be an active vendor of this society");
        }
    }

    private Task openTask(UUID tenant, UUID task) {
        Task current = findTask(tenant, task, true);
        if (current.status() == TaskStatus.DONE || current.status() == TaskStatus.SKIPPED
                || current.status() == TaskStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This task is already "
                    + current.status().name().toLowerCase(Locale.ROOT));
        }
        return current;
    }

    private Schedule findSchedule(UUID tenant, UUID schedule, boolean lock) {
        return jdbc.query(lock ? SCHEDULE_BY_ID_LOCKED : SCHEDULE_BY_ID, scheduleRow, tenant, schedule)
                .stream().findFirst().orElseThrow(Maintenance::notFound);
    }

    private Task findTask(UUID tenant, UUID task, boolean lock) {
        return jdbc.query(lock ? TASK_BY_ID_LOCKED : TASK_BY_ID, taskRow, tenant, task)
                .stream().findFirst().orElseThrow(Maintenance::notFound);
    }

    private UUID member(UUID tenant, UUID identity) {
        return memberships.approvedMembershipOf(tenant, identity)
                .orElseThrow(() -> new AccessDeniedException("An approved society member is required"));
    }

    private static String rule(String rrule) {
        try {
            return Recurrence.parse(rrule).text();
        } catch (IllegalArgumentException exception) {
            throw invalid(exception.getMessage());
        }
    }

    private String checklist(List<String> items) {
        return json.writeValueAsString(items.stream().map(String::strip).toList());
    }

    private static String failures(Task task, List<ItemResult> failed) {
        return abbreviate("Planned maintenance due on " + task.dueOn() + " found these problems:\n"
                + failed.stream().map(result -> "- " + result.item() + (result.note() == null ? "" : ": "
                        + result.note())).collect(Collectors.joining("\n")), 4000);
    }

    private static String abbreviate(String value, int length) {
        return value.length() <= length ? value : value.substring(0, length - 1) + "…";
    }

    private Schedule schedule(ResultSet rs, int row) throws SQLException {
        return new Schedule(rs.getObject("id", UUID.class), rs.getObject("asset_id", UUID.class),
                rs.getString("title"), rs.getString("rrule"), rs.getString("timezone"),
                rs.getObject("starts_on", LocalDate.class), json.readValue(rs.getString("checklist"), TEXTS),
                AssigneeKind.valueOf(rs.getString("assignee_kind")), rs.getObject("assignee_id", UUID.class),
                rs.getInt("reminder_days_before"), rs.getLong("version"), rs.getBoolean("active"),
                rs.getTimestamp("created_at").toInstant());
    }

    private Task task(ResultSet rs, int row) throws SQLException {
        Timestamp completedAt = rs.getTimestamp("completed_at");
        String result = rs.getString("checklist_result");
        return new Task(rs.getObject("id", UUID.class), rs.getObject("schedule_id", UUID.class),
                rs.getLong("schedule_version"), rs.getObject("asset_id", UUID.class), rs.getString("title"),
                AssigneeKind.valueOf(rs.getString("assignee_kind")), rs.getObject("assignee_id", UUID.class),
                json.readValue(rs.getString("checklist"), TEXTS), rs.getObject("due_on", LocalDate.class),
                TaskStatus.valueOf(rs.getString("status")), completedAt == null ? null : completedAt.toInstant(),
                rs.getObject("completed_by", UUID.class), result == null ? null : json.readValue(result, RESULTS),
                rs.getString("remarks"), rs.getObject("ticket_id", UUID.class));
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BadRequestException invalid(String detail) {
        return new BadRequestException("Validation failed", detail, null);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
