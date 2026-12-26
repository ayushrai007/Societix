package com.societix.assets.api;

import com.societix.assets.internal.Maintenance;
import com.societix.assets.internal.Maintenance.AssigneeKind;
import com.societix.assets.internal.Maintenance.ItemResult;
import com.societix.assets.internal.Maintenance.Outcome;
import com.societix.assets.internal.Maintenance.Schedule;
import com.societix.assets.internal.Maintenance.ScheduleDetails;
import com.societix.assets.internal.Maintenance.Task;
import com.societix.assets.internal.Maintenance.TaskStatus;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Planned maintenance (SOC-261), in the request's verified society. Dates are whole days
 * ({@code 2026-12-25}) in the schedule's time zone.
 */
@RestController
@RequestMapping("/api/v1")
public class MaintenanceController {

    private static final String SCHEDULES = "/maintenance-schedules";
    private static final String TASKS = "/maintenance-tasks";
    private static final String WRITERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'FACILITY_MANAGER')";
    private static final String READERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'FACILITY_MANAGER', 'AUDITOR')";

    private final Maintenance maintenance;
    private final IdempotentCommands idempotent;

    public MaintenanceController(Maintenance maintenance, IdempotentCommands idempotent) {
        this.maintenance = maintenance;
        this.idempotent = idempotent;
    }

    @GetMapping(SCHEDULES)
    @PreAuthorize(READERS)
    public CursorPage<Schedule> schedules(@RequestParam(required = false) UUID assetId,
            @RequestParam(required = false) Boolean active) {
        return new CursorPage<>(maintenance.schedules(RequestTenantContext.require(), assetId, active), null);
    }

    @GetMapping(SCHEDULES + "/{scheduleId}")
    @PreAuthorize(READERS)
    public Schedule schedule(@PathVariable UUID scheduleId) {
        return maintenance.schedule(RequestTenantContext.require(), scheduleId);
    }

    @PostMapping(SCHEDULES)
    @PreAuthorize(WRITERS)
    public ResponseEntity<Schedule> createSchedule(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewSchedule request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/maintenance-schedules", idempotencyKey, List.of(actor, request),
                Schedule.class, () -> {
                    Schedule schedule = maintenance.createSchedule(tenant, actor, request.details());
                    return ResponseEntity.created(URI.create("/api/v1" + SCHEDULES + "/" + schedule.id())).body(schedule);
                });
    }

    @PatchMapping(SCHEDULES + "/{scheduleId}")
    @PreAuthorize(WRITERS)
    public Schedule updateSchedule(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID scheduleId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @Valid @RequestBody ScheduleChange request) {
        return maintenance.updateSchedule(RequestTenantContext.require(), actor(jwt), scheduleId,
                ExpectedVersion.of(request.expectedVersion(), ifMatch), request.details());
    }

    /** Tasks in due-date order. {@code from} and {@code to} are due dates, both included. */
    @GetMapping(TASKS)
    @PreAuthorize(READERS)
    public CursorPage<Task> tasks(@RequestParam(required = false) TaskStatus status,
            @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) UUID assetId, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return maintenance.tasks(RequestTenantContext.require(), status, from, to, assetId, Cursors.decode(cursor),
                Cursors.limit(limit));
    }

    @GetMapping(TASKS + "/{taskId}")
    @PreAuthorize(READERS)
    public Task task(@PathVariable UUID taskId) {
        return maintenance.task(RequestTenantContext.require(), taskId);
    }

    @PostMapping(TASKS + "/{taskId}/complete")
    @PreAuthorize(WRITERS)
    public ResponseEntity<Task> complete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID taskId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody Completion request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/maintenance-tasks/complete", idempotencyKey,
                List.of(actor, taskId, request), Task.class, () -> ResponseEntity.ok(maintenance.complete(tenant,
                        actor, taskId, request.results().stream()
                                .map(result -> new ItemResult(null, result.outcome(), result.note())).toList(),
                        request.remarks(), Boolean.TRUE.equals(request.raiseTicket()))));
    }

    @PostMapping(TASKS + "/{taskId}/skip")
    @PreAuthorize(WRITERS)
    public ResponseEntity<Task> skip(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID taskId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody Skip request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/maintenance-tasks/skip", idempotencyKey,
                List.of(actor, taskId, request), Task.class,
                () -> ResponseEntity.ok(maintenance.skip(tenant, actor, taskId, request.remarks())));
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    /**
     * {@code rrule} is a subset of RFC 5545, such as {@code FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=1}.
     * {@code startsOn} is the first date it can fall on (today when left out).
     */
    public record NewSchedule(
            @NotNull UUID assetId, @NotBlank @Size(max = 120) String title, @NotBlank @Size(max = 200) String rrule,
            @AssetController.DateOnly LocalDate startsOn,
            @NotEmpty @Size(max = 50) List<@NotBlank @Size(max = 200) String> checklist,
            @NotNull AssigneeKind assigneeKind, @NotNull UUID assigneeId,
            @Min(0) @Max(60) Integer reminderDaysBefore) {
        ScheduleDetails details() {
            return new ScheduleDetails(assetId, title, rrule, startsOn, checklist, assigneeKind, assigneeId,
                    reminderDaysBefore, null);
        }
    }

    /** Every field but {@code expectedVersion} is optional; a field left out keeps its value. */
    public record ScheduleChange(
            @PositiveOrZero Long expectedVersion,
            @Size(max = 120) @Pattern(regexp = "(?s).*\\S.*", message = "must not be blank") String title,
            @Size(min = 1, max = 200) String rrule,
            @Size(min = 1, max = 50) List<@NotBlank @Size(max = 200) String> checklist,
            AssigneeKind assigneeKind, UUID assigneeId, @Min(0) @Max(60) Integer reminderDaysBefore,
            Boolean active) {
        ScheduleDetails details() {
            return new ScheduleDetails(null, title, rrule, null, checklist, assigneeKind, assigneeId,
                    reminderDaysBefore, active);
        }
    }

    /** One result for each checklist item, in checklist order. */
    public record Completion(@NotEmpty @Size(max = 50) List<@NotNull @Valid Result> results,
                             @Size(max = 1000) String remarks, Boolean raiseTicket) {}

    public record Result(@NotNull Outcome outcome, @Size(max = 500) String note) {}

    public record Skip(@NotBlank @Size(max = 1000) String remarks) {}

}
