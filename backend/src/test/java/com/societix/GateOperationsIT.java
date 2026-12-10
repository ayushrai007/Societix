package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.gate.api.GateController.CheckIn;
import com.societix.gate.api.GateController.Decision;
import com.societix.gate.api.GateController.Operation;
import com.societix.gate.api.GateController.Push;
import com.societix.gate.internal.GateOperations;
import com.societix.platform.outbox.internal.OutboxEventProcessor;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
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
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired GateOperations gate;
    @Autowired OutboxEventProcessor processor;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @Test
    void replaysMergeDeterministicallyAndDeliverOnlyOneResidentNotification() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID visit = UUID.randomUUID();
        CheckIn newer = checkIn(resident, visit, "Newer", "1770000000000:000000000001");
        CheckIn older = checkIn(resident, visit, "Older", "1770000000000:000000000000");
        inTenant(tenant, () -> gate.push(tenant, List.of(newer, older)));
        var replay = inTenant(tenant, () -> gate.push(tenant, List.of(older, newer)));
        assertThat(replay.accepted()).containsExactly(older.operationId(), newer.operationId());
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident)))
                .extracting(Operation::visitorName).containsExactly("Newer");

        var logged = events(tenant, "gate.visit.logged");
        assertThat(logged).hasSize(2);
        logged.forEach(event -> assertThat(processor.process(tenant, event)).isTrue());
        var notification = events(tenant, "notification.requested");
        assertThat(notification).hasSize(1);
        assertThat(processor.process(tenant, notification.getFirst())).isTrue();
        assertThat(inTenant(tenant, () -> jdbc.queryForObject(
                "SELECT count(*) FROM resident_notification WHERE resident_id = ?", Integer.class, resident)))
                .isEqualTo(1);

        for (int replayNumber = 0; replayNumber < 2; replayNumber++) {
            var choice = inTenant(tenant, () -> gate.decide(tenant, resident, visit, Decision.APPROVED));
            assertThat(choice.kind()).isEqualTo("APPROVED");
        }
        assertThat(inTenant(tenant, () -> gate.pending(tenant, resident))).isEmpty();
        assertThat(inTenant(tenant, () -> gate.pull(tenant, 0))).extracting(Operation::kind)
                .containsExactly("CHECK_IN", "CHECK_IN", "APPROVED");
    }

    @Test
    void tenantCannotReadAnothersOperationsOrCheckInAgainstAnothersResident() {
        UUID tenant = society();
        UUID resident = resident(tenant);
        UUID other = society();
        CheckIn operation = checkIn(resident, UUID.randomUUID(), "Visitor", "1770000000000:000000000000");
        inTenant(tenant, () -> gate.push(tenant, List.of(operation)));
        assertThat(inTenant(other, () -> gate.pull(tenant, 0))).isEmpty();
        var rejected = inTenant(other, () -> gate.push(other, List.of(operation)));
        assertThat(rejected.rejected()).containsExactly(operation.operationId());
        assertThat(inTenant(other, () -> gate.pull(other, 0))).isEmpty();
    }

    @Test
    void guardAndAddressedResidentUseTheApiWithTheirVerifiedSocietyAndRole() throws Exception {
        UUID tenant = society();
        UUID guard = member(tenant, "SECURITY_GUARD", "GUARD");
        UUID recipient = resident(tenant);
        UUID neighbour = resident(tenant);
        UUID visit = UUID.randomUUID();
        var operation = checkIn(recipient, visit, "Visitor", "1770000000000:000000000000");
        String push = json.writeValueAsString(new Push(List.of(operation)));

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
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/gate/visits/{id}/decision", visit).with(token(tenant, recipient, "OWNER"))
                        .contentType("application/json").content(decision))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("DENIED"));
        mvc.perform(get("/api/v1/gate/sync").with(token(tenant, guard, "GUARD")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].kind").value("DENIED"));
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

    private CheckIn checkIn(UUID resident, UUID visit, String name, String hlc) {
        return new CheckIn(visit, resident, name, UUID.randomUUID() + ":000000000001", hlc);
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
