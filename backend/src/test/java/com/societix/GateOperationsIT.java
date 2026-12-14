package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.internal.GateOperations;
import com.societix.platform.identity.resident.ResidentDirectory.Unit;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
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
    private final UUID device = UUID.randomUUID();
    private final AtomicInteger counter = new AtomicInteger();
    private final String deviceKey = "ab".repeat(32);
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired GateOperations gate;
    @Autowired OutboxEventProcessor processor;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @Test
    void replaysMergeDeterministicallyAndNotifyEachApprovedOccupantOnce() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID coResident = member(tenant, "RESIDENT", "TENANT");
        Unit flat = flat(tenant, resident, coResident);
        UUID visit = UUID.randomUUID();
        CheckIn newer = checkIn(flat, resident, visit, "Newer", "1770000000000:000000000001");
        CheckIn older = checkIn(flat, resident, visit, "Older", "1770000000000:000000000000");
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
        CheckIn operation = checkIn(flat(tenant, resident), resident, UUID.randomUUID(), "Visitor", "1770000000000:000000000000");
        inTenant(tenant, () -> gate.push(tenant, resident, push(operation)));
        assertThat(inTenant(other, () -> gate.pull(tenant, 0))).isEmpty();
        assertThat(inTenant(other, () -> gate.units(tenant, null))).isEmpty();
        var rejected = inTenant(other, () -> gate.push(other, resident, push(operation)));
        assertThat(rejected.rejected()).containsExactly(operation.operationId());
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
        var operation = checkIn(flat, guard, visit, "Visitor", "1770000000000:000000000000");
        String push = json.writeValueAsString(push(operation));

        mvc.perform(get("/api/v1/gate/units").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].unitId").value(flat.unitId().toString()))
                .andExpect(jsonPath("$[0].routingVersion").value(flat.routingVersion()))
                .andExpect(jsonPath("$[0].residentId").doesNotExist());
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
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].visitId").value(visit.toString()));
        mvc.perform(get("/api/v1/gate/visits").with(token(tenant, neighbour, "OWNER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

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
                device + ":000000000001", "1770000000000:000000000000");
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
                        .claim("tenantId", tenant.toString()).claim("userId", identity.toString())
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
        var original = checkIn(stale, former, UUID.randomUUID(), "Before move", "1770000000000:000000000000");
        assertThat(inTenant(tenant, () -> gate.push(tenant, former, push(original))).accepted())
                .containsExactly(original.operationId());
        inTenant(tenant, () -> {
            jdbc.update("UPDATE unit_occupancy SET ended_at = now() WHERE unit_id = ?", stale.unitId());
            return occupy(tenant, stale.unitId(), incoming);
        });
        var offline = checkIn(stale, former, UUID.randomUUID(), "Offline arrival", "1770000000000:000000000001");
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
        var offline = checkIn(stale, guard, UUID.randomUUID(), "Saved visitor", "1770000000000:000000000000");
        inTenant(tenant, () -> occupy(tenant, stale.unitId(), newOccupant));
        assertThat(inTenant(tenant, () -> gate.push(tenant, guard, push(offline))).rejected())
                .containsExactly(offline.operationId());
        assertThat(events(tenant, "gate.visit.logged")).isEmpty();

        Unit current = inTenant(tenant, () -> gate.units(tenant, null)).getFirst();
        var retry = new CheckIn(offline.visitId(), current.unitId(), current.routingVersion(),
                offline.capturedBy(), offline.visitorName(), device + ":000000000002",
                "1770000000000:000000000001", offline.operationId());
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
        var operation = checkIn(flat, guard, UUID.randomUUID(), "Saved visitor", "1770000000000:000000000000");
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
        assertRlsDenied(() -> inTenant(tenantB, () -> jdbc.update(
                "INSERT INTO gate_device VALUES (?, ?, decode(repeat('00', 32), 'hex'))", tenantA, UUID.randomUUID())));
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

        var operation = checkIn(current, approved, UUID.randomUUID(), "Visitor", "1770000000000:000000000000");
        assertThat(inTenant(tenant, () -> gate.push(tenant, approved, push(operation))).accepted())
                .containsExactly(operation.operationId());
        assertThat(inTenant(tenant, () -> gate.notificationRecipients(tenant, shared.unitId(), operation.visitId())))
                .containsExactly(approved);
        assertThat(inTenant(tenant, () -> gate.pending(tenant, suspended))).isEmpty();
        assertThatThrownBy(() -> inTenant(tenant, () -> gate.decide(tenant, suspended, operation.visitId(), Decision.DENIED)))
                .isInstanceOf(com.societix.gate.internal.GateDecisionException.class);
    }

    private void assertRlsDenied(Runnable attempt) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataAccessException.class, failure ->
                assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(
                        SQLException.class, sql -> assertThat(sql.getSQLState()).isEqualTo("42501")));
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
                    CASE WHEN roles @> '["TENANT"]'::jsonb THEN 'TENANT' ELSE 'OWNER' END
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
