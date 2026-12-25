package com.societix;

import static org.hamcrest.Matchers.nullValue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.gate.api.GateController.Category;
import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.DeliveryMode;
import com.societix.gate.api.GateController.Device;
import com.societix.gate.api.GateController.Policy;
import com.societix.gate.api.GateController.TimeoutAction;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.internal.GateOperations;
import com.societix.platform.identity.resident.ResidentDirectory.Unit;
import com.societix.platform.jobs.DueWorkJob;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.SmartLifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class GateOperationsIT {
    private final String captured = Long.toString(Instant.now().minusSeconds(60).toEpochMilli());
    private final UUID device = UUID.randomUUID();
    private final AtomicInteger counter = new AtomicInteger();
    private final String deviceKey = "ab".repeat(32);
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired GateOperations gate;
    @Autowired org.flywaydb.core.Flyway flyway;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("gateMaintenance") DueWorkJob maintenance;
    @Autowired OutboxEventProcessor processor;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("gateStartupPurge") SmartLifecycle startupPurge;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @Test
    void replaysMergeDeterministicallyAndNotifyEachApprovedOccupantOnce() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID coResident = member(tenant, "RESIDENT", "TENANT");
        Unit flat = flat(tenant, resident, coResident);
        UUID visit = UUID.randomUUID();
        CheckIn newer = checkIn(flat, resident, visit, "Newer", captured + ":000000000001");
        CheckIn older = checkIn(flat, resident, visit, "Older", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, resident, push(newer, older)));
        var replay = inTenant(tenant, () -> gate.push(tenant, resident, push(older, newer)));
        assertThat(replay.accepted()).containsExactly(older.operationId(), newer.operationId());
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident)))
                .extracting(Operation::visitorName).containsExactly("Newer");

        var logged = events(tenant, "gate.visit.logged");
        assertThat(logged).hasSize(2);
        logged.forEach(event -> assertThat(processor.process(tenant, event)).isTrue());
        var notification = events(tenant, "notification.requested");
        assertThat(notification).hasSize(2);
        notification.forEach(event -> assertThat(processor.process(tenant, event)).isTrue());
        assertThat(inTenant(tenant, () -> jdbc.queryForList(
                "SELECT resident_id FROM resident_notification", UUID.class)))
                .containsExactlyInAnyOrder(resident, coResident);
        assertThat(inTenant(tenant, () -> gate.pending(tenant, coResident))).hasSize(1);

        for (int replayNumber = 0; replayNumber < 2; replayNumber++) {
            var choice = inTenant(tenant, () -> gate.decide(tenant, resident, visit, Decision.APPROVED));
            assertThat(choice.kind()).isEqualTo("APPROVED");
        }
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.pending(tenant, coResident))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).extracting(Operation::kind)
                .containsExactly("CHECK_IN", "CHECK_IN", "APPROVED");
    }

    @Test
    void tenantCannotReadAnotherSocietysDirectoryOrCheckInAgainstItsUnit() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID other = society();
        CheckIn operation = checkIn(flat(tenant, resident), resident, UUID.randomUUID(), "Visitor", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, resident, push(operation)));
        assertThat(inTenant(other, () -> gate.pull(tenant, 0))).isEmpty();
        assertThat(inTenant(other, () -> gate.units(tenant, null))).isEmpty();
        assertThatThrownBy(() -> inTenant(other, () -> gate.push(other, resident, push(operation))))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        UUID otherDevice = UUID.randomUUID();
        var foreignUnit = new CheckIn(operation.visitId(), operation.unitId(), operation.routingVersion(), resident,
                operation.visitorName(), otherDevice + ":000000000001", operation.hlc());
        assertThat(inTenant(other, () -> gate.push(other, resident,
                new Push(otherDevice, deviceKey, List.of(foreignUnit)))).rejected()).containsExactly(foreignUnit.operationId());
        assertThat(inTenant(other, () -> gate.pull(other, 0))).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM gate_operation")).isEmpty();
        assertThatThrownBy(() -> inTenant(other, () -> jdbc.update("""
                INSERT INTO gate_operation (tenant_id, operation_id, visit_id, unit_id, kind, recorded_by)
                VALUES (?, ?, ?, ?, 'DENIED', ?)
                """, tenant, UUID.randomUUID().toString(), UUID.randomUUID(), operation.unitId(), resident)))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void guardAndAddressedResidentUseTheApiWithTheirVerifiedSocietyAndRole() throws Exception {
        UUID tenant = society();
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID recipient = resident(tenant);
        UUID neighbour = resident(tenant);
        UUID visit = UUID.randomUUID();
        Unit flat = flat(tenant, recipient);
        var operation = checkIn(flat, guard, visit, "Visitor", captured + ":000000000000");
        String push = json.writeValueAsString(push(operation));

        mvc.perform(get("/api/v1/gate/units").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unitId").value(flat.unitId().toString()))
                .andExpect(jsonPath("$.items[0].routingVersion").value(flat.routingVersion()))
                .andExpect(jsonPath("$.items[0].residentId").doesNotExist())
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        mvc.perform(get("/api/v1/gate/units?cursor=not-a-cursor").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/gate/units").with(token(tenant, recipient, "OWNER")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/gate/sync").with(token(tenant, recipient, "OWNER"))
                        .contentType("application/json").content(push))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/gate/sync").with(token(tenant, guard, "GUARD"))
                        .contentType("application/json").content(push))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted[0]").value(operation.operationId()));

        mvc.perform(get("/api/v1/gate/visits").with(token(tenant, recipient, "OWNER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/me/visits").with(token(tenant, recipient, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].visitId").value(visit.toString()));
        mvc.perform(get("/api/v1/me/visits").with(token(tenant, neighbour, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        String decision = "{\"decision\":\"DENIED\"}";
        mvc.perform(put("/api/v1/gate/visits/{id}/decision", visit).with(token(tenant, neighbour, "OWNER"))
                        .contentType("application/json").content(decision))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-404-GATE-VISIT"));
        mvc.perform(put("/api/v1/gate/visits/{id}/decision", visit).with(token(tenant, recipient, "OWNER"))
                        .contentType("application/json").content(decision))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("DENIED"));
        mvc.perform(put("/api/v1/gate/visits/{id}/decision", visit).with(token(tenant, recipient, "OWNER"))
                        .contentType("application/json").content("{\"decision\":\"APPROVED\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SOC-409-GATE-DECISION"));
        mvc.perform(get("/api/v1/gate/sync").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].kind").value("DENIED"));
    }

    @Test
    void guardHandoffKeepsAttributionAndRejectsFutureClockAndWrongDeviceSecret() throws Exception {
        UUID tenant = society();
        UUID recipient = resident(tenant);
        UUID guardA = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID guardB = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, recipient);
        var original = new CheckIn(UUID.randomUUID(), flat.unitId(), flat.routingVersion(), guardA, "Visitor",
                device + ":000000000001", captured + ":000000000000");
        var future = new CheckIn(UUID.randomUUID(), flat.unitId(), flat.routingVersion(), guardB, "Visitor",
                device + ":000000000002", Instant.now().plusSeconds(600).toEpochMilli() + ":000000000000");
        mvc.perform(post("/api/v1/gate/sync").with(token(tenant, guardB, "GUARD"))
                        .contentType("application/json").content(json.writeValueAsString(push(original, future))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted[0]").value(original.operationId()))
                .andExpect(jsonPath("$.rejected[0]").value(future.operationId()));
        var attribution = inTenant(tenant, () -> jdbc.queryForMap("""
                SELECT recorded_by, captured_by, device_id, received_at FROM gate_operation
                WHERE operation_id = ?
                """, original.operationId()));
        assertThat(attribution).containsEntry("recorded_by", guardB)
                .containsEntry("captured_by", guardA).containsEntry("device_id", device);
        assertThat(attribution.get("received_at")).isNotNull();

        var impostor = new Push(device, "cd".repeat(32), List.of(original));
        mvc.perform(post("/api/v1/gate/sync").with(token(tenant, guardA, "GUARD"))
                        .contentType("application/json").content(json.writeValueAsString(impostor)))
                .andExpect(status().isForbidden());
    }

    private Push push(CheckIn... operations) {
        return new Push(device, deviceKey, List.of(operations));
    }

    private RequestPostProcessor token(UUID tenant, UUID identity, String role) {
        return jwt().jwt(token -> token.subject("gate-test-" + identity)
                        .claim("tenantId", tenant.toString()).claim("auth_time", Instant.now())
                .claim("userId", identity.toString())
                        .claim("authorizationVersion", 1).claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private List<UUID> events(UUID tenant, String type) {
        return inTenant(tenant, () -> jdbc.queryForList(
                "SELECT id FROM outbox WHERE event_type = ?", UUID.class, type));
    }

    @Test
    void staleDirectoryCannotRouteToNewOccupantsAndFormerOccupantsLoseAccess() {
        UUID tenant = society();
        UUID former = resident(tenant);
        UUID incoming = resident(tenant);
        Unit stale = flat(tenant, former);
        var original = checkIn(stale, former, UUID.randomUUID(), "Before move", captured + ":000000000000");
        assertThat(inTenant(tenant, () -> gate.push(tenant, former, push(original))).accepted())
                .containsExactly(original.operationId());
        inTenant(tenant, () -> {
            jdbc.update("UPDATE unit_occupancy SET ended_at = now(), moved_out_on = moved_in_on WHERE unit_id = ?", stale.unitId());
            return occupy(tenant, stale.unitId(), incoming);
        });
        var offline = checkIn(stale, former, UUID.randomUUID(), "Offline arrival", captured + ":000000000001");
        assertThat(inTenant(tenant, () -> gate.push(tenant, former, push(offline))).rejected())
                .containsExactly(offline.operationId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, former, push(original))).accepted())
                .containsExactly(original.operationId());
        assertThat(inTenant(tenant, () -> gate.pending(tenant, former))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.pending(tenant, incoming))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, stale.unitId(), original.visitId())))
                .isEmpty();
        assertThatThrownBy(() -> inTenant(tenant, () -> gate.decide(tenant, former, original.visitId(), Decision.DENIED)))
                .isInstanceOf(com.societix.gate.internal.GateDecisionException.class);
    }

    @Test
    void confirmedRetryDeliversTheSavedVisitAfterAnOccupantJoins() {
        UUID tenant = society();
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID originalOccupant = resident(tenant);
        UUID newOccupant = resident(tenant);
        Unit stale = flat(tenant, originalOccupant);
        var offline = checkIn(stale, guard, UUID.randomUUID(), "Saved visitor", captured + ":000000000000");
        inTenant(tenant, () -> occupy(tenant, stale.unitId(), newOccupant));
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(offline))).rejected())
                .containsExactly(offline.operationId());
        assertThat(events(tenant, "gate.visit.logged")).isEmpty();

        Unit current = inTenant(tenant, () -> gate.units(tenant, null)).getFirst();
        var retry = new CheckIn(offline.visitId(), current.unitId(), current.routingVersion(),
                offline.capturedBy(), offline.visitorName(), device + ":000000000002",
                captured + ":000000000001", offline.operationId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(retry))).accepted())
                .containsExactly(retry.operationId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(retry))).accepted())
                .containsExactly(retry.operationId());
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).extracting(Operation::visitId)
                .containsExactly(offline.visitId());
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT retry_of FROM gate_operation WHERE operation_id = ?", String.class, retry.operationId())))
                .isEqualTo(offline.operationId());

        var logged = events(tenant, "gate.visit.logged");
        assertThat(logged).hasSize(1);
        logged.forEach(event -> assertThat(processor.process(tenant, event)).isTrue());
        events(tenant, "notification.requested").forEach(event ->
                assertThat(processor.process(tenant, event)).isTrue());
        assertThat(inTenant(tenant, () -> jdbc.queryForList("SELECT resident_id FROM resident_notification", UUID.class)))
                .containsExactlyInAnyOrder(originalOccupant, newOccupant);
    }

    @Test
    void deviceAndRecipientTablesRejectForeignTenantReadsAndWrites() {
        UUID tenantA = society();
        UUID tenantB = society();
        UUID resident = resident(tenantA);
        UUID guard = member(tenantA, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenantA, resident);
        var operation = checkIn(flat, guard, UUID.randomUUID(), "Saved visitor", captured + ":000000000000");
        inTenant(tenantA, () -> gate.push(tenantA, guard, push(operation)));

        assertThat(inTenant(tenantA, () -> jdbc.queryForList("SELECT device_id FROM gate_device", UUID.class)))
                .containsExactly(device);
        assertThat(inTenant(tenantA, () -> jdbc.queryForList("SELECT resident_id FROM gate_visit_recipient", UUID.class)))
                .containsExactly(resident);
        assertThat(inTenant(tenantB, () -> jdbc.queryForList("SELECT * FROM gate_device"))).isEmpty();
        assertThat(inTenant(tenantB, () -> jdbc.queryForList("SELECT * FROM gate_visit_recipient"))).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM gate_device")).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM gate_visit_recipient")).isEmpty();

        var occupancy = inTenant(tenantA, () -> jdbc.queryForObject(
                "SELECT occupancy_id FROM gate_visit_recipient", UUID.class));
        var entryPoint = inTenant(tenantA, () -> jdbc.queryForObject("SELECT id FROM gate_entry_point", UUID.class));
        assertRlsDenied(() -> inTenant(tenantB, () -> jdbc.update(
                "INSERT INTO gate_device VALUES (?, ?, ?, decode(repeat('00', 32), 'hex'))",
                tenantA, UUID.randomUUID(), entryPoint)));
        for (String table : List.of("gate_entry_point", "gate_visit", "gate_guard_shift", "gate_policy",
                "gate_delivery_preference", "gate_parcel")) {
            assertThat(inTenant(tenantB, () -> jdbc.queryForList("SELECT * FROM " + table + " WHERE tenant_id = ?", tenantA)))
                    .isEmpty();
        }
        assertRlsDenied(() -> inTenant(tenantB, () -> jdbc.update(
                "INSERT INTO gate_visit_recipient VALUES (?, ?, ?, ?)", tenantA, UUID.randomUUID(), occupancy, resident)));
    }

    @Test
    void suspendedOccupantIsNotNotifiedOrAuthorized() {
        UUID tenant = society();
        UUID approved = resident(tenant);
        UUID suspended = resident(tenant);
        Unit shared = flat(tenant, approved, suspended);
        inTenant(tenant, () -> jdbc.update(
                "UPDATE society_membership SET status = 'SUSPENDED' WHERE identity_id = ?", suspended));
        Unit current = inTenant(tenant, () -> gate.units(tenant, null)).getFirst();
        assertThat(current.routingVersion()).isNotEqualTo(shared.routingVersion());

        var operation = checkIn(current, approved, UUID.randomUUID(), "Visitor", captured + ":000000000000");
        assertThat(inTenant(tenant, () -> gate.push(tenant, approved, push(operation))).accepted())
                .containsExactly(operation.operationId());
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, shared.unitId(), operation.visitId())))
                .containsExactly(approved);
        assertThat(inTenant(tenant, () -> gate.pending(tenant, suspended))).isEmpty();
        assertThatThrownBy(() -> inTenant(tenant, () -> gate.decide(tenant, suspended, operation.visitId(), Decision.DENIED)))
                .isInstanceOf(com.societix.gate.internal.GateDecisionException.class);
    }

    @Test
    void expiredOfflineChecksSyncWithoutNamesOrApprovalAndCanBeReplayed() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        var current = checkIn(flat, guard, UUID.randomUUID(), "Fresh visitor", captured + ":000000000000");
        String oldHlc = Instant.now().minus(31, ChronoUnit.DAYS).toEpochMilli() + ":000000000000";
        var old = new CheckIn(UUID.randomUUID(), flat.unitId(), "0".repeat(64), guard, null,
                device + ":000000000002", oldHlc, null, Category.DELIVERY, true);
        var batch = push(old, current);
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, batch)).accepted())
                .containsExactly(old.operationId(), current.operationId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, batch)).accepted())
                .containsExactly(old.operationId(), current.operationId());
        assertThat(events(tenant, "gate.visit.logged")).hasSize(1);
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident))).extracting(Operation::visitorName)
                .containsExactly("Fresh visitor");

        var redactedReplay = new CheckIn(current.visitId(), current.unitId(), current.routingVersion(), current.capturedBy(),
                null, current.operationId(), current.hlc(), null, current.category(), true);
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(redactedReplay))).accepted())
                .containsExactly(current.operationId());
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident))).extracting(Operation::visitorName)
                .containsExactly("Fresh visitor");

        ageArrival(tenant, current.visitId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(redactedReplay))).accepted())
                .containsExactly(current.operationId());
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(current))).accepted())
                .containsExactly(current.operationId());
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0)).stream().filter(row -> row.kind().equals("CHECK_IN")))
                .hasSize(2).allMatch(row -> row.visitorName() == null);
    }

    @Test
    void quietHoursDenyWithoutPromptAndExitOnlyRecordsOnce() throws Exception {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID secretary = member(tenant, "RESIDENT", "SECRETARY");
        Unit flat = flat(tenant, resident);
        var walkIn = checkIn(flat, guard, UUID.randomUUID(), "Visitor", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, guard, push(walkIn)));
        inTenant(tenant, () -> gate.decide(tenant, resident, walkIn.visitId(), Decision.APPROVED));
        for (int repeat = 0; repeat < 2; repeat++) {
            mvc.perform(post("/api/v1/gate/visits/{visitId}/exit", walkIn.visitId()).with(token(tenant, guard, "GUARD")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("EXITED"));
        }
        mvc.perform(get("/api/v1/gate/visits").param("state", "EXITED").param("unitId", flat.unitId().toString())
                        .with(token(tenant, secretary, "SECRETARY")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].state").value("EXITED"))
                .andExpect(jsonPath("$.items[0].exitedAt").exists());
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).filteredOn(row -> row.kind().equals("EXITED")).hasSize(1);

        var local = java.time.LocalTime.now(java.time.ZoneOffset.UTC);
        String policy = json.writeValueAsString(new com.societix.gate.api.GateController.Policy(60,
                com.societix.gate.api.GateController.TimeoutAction.DENY, null,
                com.societix.gate.api.GateController.DeliveryMode.ASK, local.minusHours(1), local.plusHours(1), "UTC", 14));
        mvc.perform(put("/api/v1/gate/policy").with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content(policy)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/gate/retention").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.retentionDays").value(14));
        var quiet = checkIn(flat, guard, UUID.randomUUID(), "Quiet visitor", captured + ":000000000001");
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(quiet))).accepted()).containsExactly(quiet.operationId());
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, flat.unitId(), quiet.visitId()))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).filteredOn(row -> row.visitId().equals(quiet.visitId()))
                .extracting(Operation::kind).containsExactly("CHECK_IN", "TIMED_OUT", "DENIED");
    }

    @Test
    void guardHandoverRequiresFreshAuthenticationAndKeepsTheEntrance() {
        UUID tenant = society();
        UUID first = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID next = member(tenant, "SECURITY_GUARD", "GUARD");
        var login = new com.societix.gate.api.GateController.Device(device, deviceKey, null);
        Instant now = Instant.now();
        var started = inTenant(tenant, () -> gate.startShift(tenant, first, now, login));
        assertThatThrownBy(() -> inTenant(tenant, () -> gate.startShift(tenant, next, now.minusSeconds(900), login)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var handover = inTenant(tenant, () -> gate.startShift(tenant, next, now, login));
        assertThat(handover.id()).isNotEqualTo(started.id());
        assertThat(handover.entryPointId()).isEqualTo(started.entryPointId());
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(*) FROM gate_guard_shift WHERE ended_at IS NULL", Long.class))).isEqualTo(1);
    }

    @Test
    void scheduledMaintenanceClosesOldVisitsAndRedactsOnlyExpiredNames() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        var expired = checkIn(flat, guard, UUID.randomUUID(), "Expired visitor", captured + ":000000000000");
        var current = checkIn(flat, guard, UUID.randomUUID(), "Current visitor", captured + ":000000000001");
        inTenant(tenant, () -> gate.push(tenant, guard, push(expired, current)));
        inTenant(tenant, () -> gate.decide(tenant, resident, expired.visitId(), Decision.APPROVED));
        ageArrival(tenant, expired.visitId());

        maintenance.runDueWork();
        maintenance.runDueWork();

        assertThat(inTenant(tenant, () -> jdbc.queryForObject("""
                SELECT visitor_name IS NULL AND personal_data_expired_at IS NOT NULL
                FROM gate_operation WHERE operation_id = ?
                """, Boolean.class, expired.operationId()))).isTrue();
        assertThat(inTenant(tenant, () -> jdbc.queryForObject("""
                SELECT visitor_name FROM gate_operation WHERE operation_id = ?
                """, String.class, current.operationId()))).isEqualTo("Current visitor");
        assertThat(inTenant(tenant, () -> jdbc.queryForObject("""
                SELECT state = 'EXPIRED' AND exited_at IS NULL AND ended_at > arrived_at
                FROM gate_visit WHERE id = ?
                """, Boolean.class, expired.visitId()))).isTrue();
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0)))
                .filteredOn(row -> row.visitId().equals(expired.visitId()))
                .extracting(Operation::kind).containsExactly("CHECK_IN", "APPROVED", "EXPIRED");
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'DATA_DELETED'", Long.class))).isEqualTo(1L);
    }

    // SOC-141: an incident hold is recorded explicitly and pauses deletion for that visit only.
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void incidentHoldKeepsOneVisitsNameUntilItIsReleased(CapturedOutput output) throws Exception {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID secretary = member(tenant, "RESIDENT", "SECRETARY");
        Unit flat = flat(tenant, resident);
        var held = checkIn(flat, guard, UUID.randomUUID(), "Held Visitor Zeta", captured + ":000000000000");
        var other = checkIn(flat, guard, UUID.randomUUID(), "Other Visitor Yota", captured + ":000000000001");
        inTenant(tenant, () -> gate.push(tenant, guard, push(held, other)));

        mvc.perform(post("/api/v1/gate/visits/{id}/holds", held.visitId()).with(token(tenant, guard, "GUARD"))
                        .contentType("application/json").content("{\"reason\":\"Complaint 2026/118\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/gate/visits/{id}/holds", held.visitId()).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/gate/visits/{id}/holds", UUID.randomUUID()).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\"Complaint 2026/118\"}"))
                .andExpect(status().isNotFound());
        String placed = mvc.perform(post("/api/v1/gate/visits/{id}/holds", held.visitId())
                        .with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\"Complaint 2026/118\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reason").value("Complaint 2026/118"))
                .andExpect(jsonPath("$.placedBy").value(membership(tenant, secretary).toString()))
                .andExpect(jsonPath("$.releasedAt").isEmpty())
                .andReturn().getResponse().getContentAsString();
        String hold = json.readTree(placed).get("id").asString();
        // Placing a hold on a visit that already has one returns that hold.
        mvc.perform(post("/api/v1/gate/visits/{id}/holds", held.visitId()).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\"Another reference\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(hold))
                .andExpect(jsonPath("$.reason").value("Complaint 2026/118"));
        mvc.perform(get("/api/v1/gate/holds").with(token(tenant, secretary, "SECRETARY")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").hasJsonPath())
                .andExpect(jsonPath("$.nextCursor").isEmpty())
                .andExpect(jsonPath("$.items[0].visitId").value(held.visitId().toString()));

        ageArrival(tenant, held.visitId());
        ageArrival(tenant, other.visitId());
        maintenance.runDueWork();

        assertThat(visitorName(tenant, held.operationId())).isEqualTo("Held Visitor Zeta");
        assertThat(visitorName(tenant, other.operationId())).isNull();
        // The database keeps a held name even from a caller that bypasses the purge.
        assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(
                "UPDATE gate_operation SET visitor_name = NULL WHERE operation_id = ?", held.operationId())))
                .hasRootCauseInstanceOf(SQLException.class)
                .rootCause().hasMessageContaining("incident hold");
        // A hold keeps the data at rest; it does not put an expired name back in front of guards.
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0)))
                .filteredOn(row -> row.visitId().equals(held.visitId()) && row.kind().equals("CHECK_IN"))
                .extracting(Operation::visitorName).containsOnlyNulls();

        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post("/api/v1/gate/holds/{id}/release", hold).with(token(tenant, secretary, "SECRETARY")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.releasedBy").value(membership(tenant, secretary).toString()));
        }
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(DISTINCT released_at) FROM gate_visit_hold WHERE id = ?", Long.class, UUID.fromString(hold))))
                .isEqualTo(1L);
        mvc.perform(get("/api/v1/gate/holds").with(token(tenant, secretary, "SECRETARY")))
                .andExpect(jsonPath("$.items.length()").value(0));
        maintenance.runDueWork();

        assertThat(visitorName(tenant, held.operationId())).isNull();
        // Mandatory privacy check: neither name ever reached the logs.
        assertThat(output.getAll()).doesNotContain("Held Visitor Zeta", "Other Visitor Yota");
    }

    // SOC-141 tenancy isolation for the new table.
    @Test
    void anotherSocietyCannotSeeReleaseOrPlaceAHold() throws Exception {
        UUID tenantA = society();
        UUID tenantB = society();
        UUID guard = member(tenantA, "SECURITY_GUARD", "GUARD");
        UUID secretaryA = member(tenantA, "RESIDENT", "SECRETARY");
        UUID secretaryB = member(tenantB, "RESIDENT", "SECRETARY");
        Unit flat = flat(tenantA, resident(tenantA));
        var visit = checkIn(flat, guard, UUID.randomUUID(), "Visitor", captured + ":000000000000");
        inTenant(tenantA, () -> gate.push(tenantA, guard, push(visit)));
        UUID hold = UUID.fromString(json.readTree(mvc.perform(post("/api/v1/gate/visits/{id}/holds", visit.visitId())
                        .with(token(tenantA, secretaryA, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\"Complaint 7\"}"))
                .andReturn().getResponse().getContentAsString()).get("id").asString());

        mvc.perform(get("/api/v1/gate/holds/{id}", hold).with(token(tenantB, secretaryB, "SECRETARY")))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/gate/holds/{id}/release", hold).with(token(tenantB, secretaryB, "SECRETARY")))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/gate/visits/{id}/holds", visit.visitId()).with(token(tenantB, secretaryB, "SECRETARY"))
                        .contentType("application/json").content("{\"reason\":\"Complaint 7\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/gate/holds").with(token(tenantB, secretaryB, "SECRETARY")))
                .andExpect(jsonPath("$.items.length()").value(0));

        assertThat(inTenant(tenantA, () -> jdbc.queryForObject(
                "SELECT count(*) FROM gate_visit_hold WHERE released_at IS NULL", Long.class))).isEqualTo(1L);
        assertThat(inTenant(tenantB, () -> jdbc.queryForObject("SELECT count(*) FROM gate_visit_hold", Long.class))).isZero();
        Long withGarbageTenant = transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', 'not-a-society', true)", String.class);
            return jdbc.queryForObject("SELECT count(*) FROM gate_visit_hold", Long.class);
        });
        Long withoutTenant = transactions.execute(status ->
                jdbc.queryForObject("SELECT count(*) FROM gate_visit_hold", Long.class));
        assertThat(withGarbageTenant).isZero();
        assertThat(withoutTenant).isZero();
        // Looked up first: a nested lookup would rebind the transaction to the other society.
        UUID memberA = membership(tenantA, secretaryA);
        UUID memberB = membership(tenantB, secretaryB);
        assertThat(inTenant(tenantB, () -> jdbc.update(
                "UPDATE gate_visit_hold SET released_by = ? WHERE id = ?", memberB, hold))).isZero();
        assertRlsDenied(() -> inTenant(tenantB, () -> jdbc.update("""
                INSERT INTO gate_visit_hold (tenant_id, id, visit_id, reason, placed_by) VALUES (?, ?, ?, 'x', ?)
                """, tenantA, UUID.randomUUID(), visit.visitId(), memberA)));
    }

    // SOC-141: a restore re-applies the purge before the system goes live.
    @Test
    void thePurgeRunsAtStartupBeforeTheWebServerSoARestoredDatabaseServesNoExpiredName() {
        UUID tenant = society();
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident(tenant));
        var restored = checkIn(flat, guard, UUID.randomUUID(), "Restored visitor", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, guard, push(restored)));
        // As after a restore: the visit is past its window but its name is back in the table.
        ageArrival(tenant, restored.visitId());

        startupPurge.start();

        assertThat(visitorName(tenant, restored.operationId())).isNull();
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'DATA_DELETED'", Long.class))).isEqualTo(1L);
        assertThat(startupPurge.isAutoStartup()).isTrue();
        // Spring Boot starts the embedded web server at DEFAULT_PHASE - 2048; a lower phase starts first.
        assertThat(startupPurge.getPhase()).isLessThan(SmartLifecycle.DEFAULT_PHASE - 2048);
    }

    @Test
    void databaseAllowsOnlyOneWayVisitorNameErasureAtRetention() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        var checkIn = checkIn(flat, guard, UUID.randomUUID(), "Original visitor", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, guard, push(checkIn)));

        assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(
                "UPDATE gate_operation SET visitor_name = 'Replacement' WHERE operation_id = ?", checkIn.operationId())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("may only be cleared");
        assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(
                "UPDATE gate_operation SET visitor_name = NULL WHERE operation_id = ?", checkIn.operationId())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("retention window has not expired");
        assertRlsDenied(() -> inTenant(tenant, () -> jdbc.update("""
                UPDATE gate_operation SET personal_data_expired_at = clock_timestamp() WHERE operation_id = ?
                """, checkIn.operationId())));

        ageArrival(tenant, checkIn.visitId());
        maintenance.runDueWork();
        assertThatThrownBy(() -> inTenant(tenant, () -> jdbc.update(
                "UPDATE gate_operation SET visitor_name = 'Restored' WHERE operation_id = ?", checkIn.operationId())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("may only be cleared");
        assertThat(inTenant(tenant, () -> jdbc.queryForObject("""
                SELECT visitor_name IS NULL AND personal_data_expired_at IS NOT NULL
                FROM gate_operation WHERE operation_id = ?
                """, Boolean.class, checkIn.operationId()))).isTrue();
    }

    @Test
    void authorizedResidentsSetDeliveryPreferencesAndExpiredPreferencesAskTheHost() throws Exception {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID neighbour = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        var allow = json.createObjectNode().put("unitId", flat.unitId().toString()).put("mode", "ALLOW_TO_DOOR");
        mvc.perform(put("/api/v1/me/delivery-preference").with(token(tenant, neighbour, "OWNER"))
                        .contentType("application/json").content(allow.toString())).andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/me/delivery-preference").with(token(tenant, resident, "OWNER"))
                        .contentType("application/json").content(allow.toString())).andExpect(status().isOk());

        var admitted = delivery(flat, guard);
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(admitted))).accepted())
                .containsExactly(admitted.operationId());
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).extracting(Operation::kind)
                .containsExactly("CHECK_IN", "APPROVED");
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, flat.unitId(), admitted.visitId()))).isEmpty();

        allow.put("mode", "LEAVE_AT_GATE");
        mvc.perform(put("/api/v1/me/delivery-preference").with(token(tenant, resident, "OWNER"))
                        .contentType("application/json").content(allow.toString())).andExpect(status().isOk());
        var left = delivery(flat, guard);
        inTenant(tenant, () -> gate.push(tenant, guard, push(left)));
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).filteredOn(row -> row.visitId().equals(left.visitId()))
                .extracting(Operation::kind).containsExactly("CHECK_IN", "DENIED");
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, flat.unitId(), left.visitId()))).isEmpty();

        allow.put("validUntil", Instant.now().minusSeconds(60).toString());
        mvc.perform(put("/api/v1/me/delivery-preference").with(token(tenant, resident, "OWNER"))
                        .contentType("application/json").content(allow.toString())).andExpect(status().isOk());
        var ask = delivery(flat, guard);
        inTenant(tenant, () -> gate.push(tenant, guard, push(ask)));
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, flat.unitId(), ask.visitId())))
                .containsExactly(resident);
    }

    @Test
    void parcelReceiptAndCollectionAreIdempotentAndUnitScoped() throws Exception {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID neighbour = resident(tenant);
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID foreign = society();
        UUID foreignGuard = member(foreign, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        UUID parcel = UUID.randomUUID();
        var receipt = json.createObjectNode().put("unitId", flat.unitId().toString()).put("carrier", "Courier");
        String path = "/api/v1/gate/parcels/{id}";
        mvc.perform(put(path, parcel).with(token(foreign, foreignGuard, "GUARD"))
                        .contentType("application/json").content(receipt.toString())).andExpect(status().isNotFound());
        for (int i = 0; i < 2; i++) {
            mvc.perform(put(path, parcel).with(token(tenant, guard, "GUARD"))
                            .contentType("application/json").content(receipt.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(parcel.toString()));
        }
        receipt.put("carrier", "Different courier");
        mvc.perform(put(path, parcel).with(token(tenant, guard, "GUARD"))
                        .contentType("application/json").content(receipt.toString())).andExpect(status().isConflict());
        mvc.perform(post(path + "/collect", parcel).with(token(tenant, neighbour, "OWNER")))
                .andExpect(status().isNotFound());
        var first = mvc.perform(post(path + "/collect", parcel).with(token(tenant, resident, "OWNER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.collectedAt").exists()).andReturn();
        var replay = mvc.perform(post(path + "/collect", parcel).with(token(tenant, resident, "OWNER")))
                .andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(json.readTree(first.getResponse().getContentAsString()));
    }

    @Test
    void entryPointsAreSecretaryManagedAndOnlyBindDevicesInsideTheirSociety() throws Exception {
        UUID tenant = society();
        UUID secretary = member(tenant, "RESIDENT", "SECRETARY");
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID foreign = society();
        UUID foreignGuard = member(foreign, "SECURITY_GUARD", "GUARD");
        String path = "/api/v1/gate/entry-points";
        String entrance = """
                {"name":"Service entrance","kind":"SERVICE"}
                """;
        mvc.perform(post(path).with(token(tenant, guard, "GUARD"))
                        .contentType("application/json").content(entrance)).andExpect(status().isForbidden());
        var result = mvc.perform(post(path).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content(entrance)).andExpect(status().isOk()).andReturn();
        UUID entryPoint = UUID.fromString(json.readTree(result.getResponse().getContentAsString()).get("id").asText());
        mvc.perform(post(path).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content(entrance)).andExpect(status().isConflict());
        mvc.perform(get(path).with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(entryPoint.toString()))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        mvc.perform(get(path).with(token(foreign, foreignGuard, "GUARD")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        var binding = json.writeValueAsString(new Device(device, deviceKey, entryPoint));
        mvc.perform(post("/api/v1/gate/shifts").with(token(foreign, foreignGuard, "GUARD"))
                        .contentType("application/json").content(binding)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/gate/shifts").with(token(tenant, guard, "GUARD"))
                        .contentType("application/json").content(binding))
                .andExpect(status().isOk()).andExpect(jsonPath("$.entryPointId").value(entryPoint.toString()));
    }

    @Test
    void onlyConfiguredDutyMemberCanDecideAfterTimeoutAndIsNotifiedOnce() throws Exception {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID secretary = member(tenant, "RESIDENT", "SECRETARY");
        UUID duty = member(tenant, "RESIDENT", "COMMITTEE_MEMBER");
        UUID other = member(tenant, "RESIDENT", "COMMITTEE_MEMBER");
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        Unit flat = flat(tenant, resident);
        UUID dutyMembership = membership(tenant, duty);
        var policy = new Policy(120, TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY, dutyMembership,
                DeliveryMode.ASK, null, null, "UTC", 30);
        mvc.perform(put("/api/v1/gate/policy").with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content(json.writeValueAsString(policy))).andExpect(status().isOk());

        var checkIn = checkIn(flat, guard, UUID.randomUUID(), "Waiting visitor", captured + ":000000000000");
        inTenant(tenant, () -> gate.push(tenant, guard, push(checkIn)));
        String path = "/api/v1/gate/visits/{id}/fallback";
        String decision = """
                {"decision":"APPROVED","reasonCode":"DUTY_CONFIRMED"}
                """;
        mvc.perform(put(path, checkIn.visitId()).with(token(tenant, duty, "COMMITTEE_MEMBER"))
                        .contentType("application/json").content(decision)).andExpect(status().isConflict());
        new JdbcTemplate(flyway.getConfiguration().getDataSource()).update("""
                UPDATE gate_visit SET approval_due_at = clock_timestamp() - interval '1 second'
                WHERE tenant_id = ? AND id = ?
                """, tenant, checkIn.visitId());
        inTenant(tenant, () -> gate.pull(tenant, 0));
        inTenant(tenant, () -> gate.pull(tenant, 0));
        assertThat(inTenant(tenant, () -> jdbc.queryForList("""
                SELECT (payload->>'residentId')::uuid FROM outbox WHERE event_type = 'notification.requested'
                """, UUID.class))).containsExactly(duty);
        mvc.perform(put(path, checkIn.visitId()).with(token(tenant, other, "COMMITTEE_MEMBER"))
                        .contentType("application/json").content(decision)).andExpect(status().isForbidden());
        mvc.perform(put(path, checkIn.visitId()).with(token(tenant, duty, "COMMITTEE_MEMBER"))
                        .contentType("application/json").content(decision))
                .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("APPROVED"));
        mvc.perform(get("/api/v1/gate/visits").with(token(tenant, secretary, "SECRETARY")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].decisionActorId").value(duty.toString()))
                .andExpect(jsonPath("$.items[0].decisionActorKind").value("COMMITTEE_ON_DUTY"));
    }

    @Test
    void gatePolicyRequiresSecretaryValidSettingsAndAnEligibleDutyMember() throws Exception {
        UUID tenant = society();
        UUID secretary = member(tenant, "RESIDENT", "SECRETARY");
        UUID resident = resident(tenant);
        UUID foreign = society();
        UUID foreignDuty = member(foreign, "RESIDENT", "COMMITTEE_MEMBER");
        String path = "/api/v1/gate/policy";
        var valid = new Policy(60, TimeoutAction.DENY, null, DeliveryMode.ASK, null, null, "UTC", 7);
        mvc.perform(put(path).with(token(tenant, resident, "OWNER"))
                        .contentType("application/json").content(json.writeValueAsString(valid))).andExpect(status().isForbidden());
        for (Policy invalid : List.of(
                new Policy(0, TimeoutAction.DENY, null, DeliveryMode.ASK, null, null, "UTC", 7),
                new Policy(60, TimeoutAction.DENY, null, DeliveryMode.ASK, null, null, "UTC", 31),
                new Policy(60, TimeoutAction.DENY, null, DeliveryMode.ASK, null, null, "Invalid/Zone", 7),
                new Policy(60, TimeoutAction.DENY, null, DeliveryMode.ASK, LocalTime.NOON, null, "UTC", 7),
                new Policy(60, TimeoutAction.DENY, null, DeliveryMode.ALLOW_TO_DOOR, null, null, "UTC", 7),
                new Policy(60, TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY, null, DeliveryMode.ASK, null, null, "UTC", 7),
                new Policy(60, TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY, membership(tenant, resident),
                        DeliveryMode.ASK, null, null, "UTC", 7),
                new Policy(60, TimeoutAction.ESCALATE_TO_COMMITTEE_ON_DUTY, membership(foreign, foreignDuty),
                        DeliveryMode.ASK, null, null, "UTC", 7),
                new Policy(60, TimeoutAction.DENY, membership(foreign, foreignDuty),
                        DeliveryMode.ASK, null, null, "UTC", 7))) {
            mvc.perform(put(path).with(token(tenant, secretary, "SECRETARY"))
                            .contentType("application/json").content(json.writeValueAsString(invalid)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(put(path).with(token(tenant, secretary, "SECRETARY"))
                        .contentType("application/json").content(json.writeValueAsString(valid)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.retentionDays").value(7));
    }

    private CheckIn delivery(Unit flat, UUID guard) {
        return new CheckIn(UUID.randomUUID(), flat.unitId(), flat.routingVersion(), guard, "Courier",
                device + ":" + "%012d".formatted(counter.incrementAndGet()), captured + ":000000000000",
                null, Category.DELIVERY, false);
    }

    private UUID membership(UUID tenant, UUID identity) {
        return inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT id FROM society_membership WHERE identity_id = ?", UUID.class, identity));
    }

    private String visitorName(UUID tenant, String operationId) {
        return inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT visitor_name FROM gate_operation WHERE operation_id = ?", String.class, operationId));
    }

    private void ageArrival(UUID tenant, UUID visit) {
        new JdbcTemplate(flyway.getConfiguration().getDataSource()).update("""
                UPDATE gate_visit SET arrived_at = clock_timestamp() - interval '31 days'
                WHERE tenant_id = ? AND id = ?
                """, tenant, visit);
    }

    private void assertRlsDenied(Runnable attempt) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataAccessException.class, failure ->
                assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(
                        SQLException.class, sql -> assertThat(sql.getSQLState()).isEqualTo("42501")));
    }

    /**
     * Review of #56: two towers can each have flat 101 on floor 1 with no free-text wing. The gate shows
     * each block's name, so a guard can tell the two households apart.
     */
    @Test
    void sameFlatNumberInTwoTowersShowsEachTowerAtTheGate() {
        UUID tenant = society();
        UUID first = resident(tenant);
        UUID second = resident(tenant);
        List<String> titles = inTenant(tenant, () -> {
            for (String tower : List.of("Tower A", "Tower B")) {
                UUID block = UUID.randomUUID();
                jdbc.update("INSERT INTO society_block (id, tenant_id, name, kind) VALUES (?, ?, ?, 'TOWER')",
                        block, tenant, tower);
                UUID unit = UUID.randomUUID();
                jdbc.update("""
                        INSERT INTO society_unit (id, tenant_id, block_id, unit_label, floor_label)
                        VALUES (?, ?, ?, '101', '1')
                        """, unit, tenant, block);
                occupy(tenant, unit, tower.equals("Tower A") ? first : second);
            }
            return gate.units(tenant, null).stream()
                    .map(unit -> java.util.stream.Stream.of(unit.label(), unit.wing(), unit.floor())
                            .filter(java.util.Objects::nonNull)
                            .collect(java.util.stream.Collectors.joining(" · ")))
                    .sorted()
                    .toList();
        });
        assertThat(titles).containsExactly("101 · Tower A · 1", "101 · Tower B · 1");
    }

    private CheckIn checkIn(Unit flat, UUID guard, UUID visit, String name, String hlc) {
        return new CheckIn(visit, flat.unitId(), flat.routingVersion(), guard, name,
                device + ":" + "%012d".formatted(counter.incrementAndGet()), hlc);
    }

    private Unit flat(UUID tenant, UUID... occupants) {
        return inTenant(tenant, () -> {
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO society_unit (id, tenant_id, unit_label, wing, floor_label)
                    VALUES (?, ?, ?, 'North', '2')
                    """, id, tenant, "Flat " + id);
            for (UUID resident : occupants) {
                occupy(tenant, id, resident);
            }
            return gate.units(tenant, null).stream().filter(unit -> unit.unitId().equals(id)).findFirst().orElseThrow();
        });
    }

    private int occupy(UUID tenant, UUID unit, UUID resident) {
        return jdbc.update("""
                INSERT INTO unit_occupancy (id, tenant_id, unit_id, membership_id, relationship)
                SELECT ?, tenant_id, ?, id,
                    CASE WHEN roles @> '["TENANT"]'::jsonb THEN 'TENANT' ELSE 'OWNER_RESIDENT' END
                FROM society_membership WHERE tenant_id = ? AND identity_id = ?
                """, UUID.randomUUID(), unit, tenant, resident);
    }

    private UUID society() {
        UUID tenant = UUID.randomUUID();
        inTenant(tenant, () -> jdbc.update("""
                INSERT INTO society (id, tenant_id, name, address, state)
                VALUES (?, ?, 'Gate Society', 'Test address', 'MH')
                """, tenant, tenant));
        return tenant;
    }

    private UUID resident(UUID tenant) {
        return member(tenant, "RESIDENT", "OWNER");
    }

    private UUID member(UUID tenant, String type, String role) {
        UUID id = UUID.randomUUID();
        inTenant(tenant, () -> {
            jdbc.update("""
                    INSERT INTO identity_account (id, firebase_uid, phone_number_cipher)
                    VALUES (?, ?, decode('00', 'hex'))
                    """, id, "gate-test-" + id);
            return jdbc.update("""
                    INSERT INTO society_membership
                        (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
                    VALUES (?, ?, ?, ?, 'APPROVED', jsonb_build_array(?::text), 1)
                    """, UUID.randomUUID(), tenant, id, type, role);
        });
        return id;
    }

    private <T> T inTenant(UUID tenant, Supplier<T> action) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return action.get();
        });
    }
}
