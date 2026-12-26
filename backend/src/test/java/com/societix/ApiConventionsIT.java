package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.domain.Society;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SOC-50 acceptance coverage: list shapes, the problem catalogue, replays, unknown fields, versions. */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ApiConventionsIT {

    private final MockMvc mockMvc;
    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;
    private final PhoneNumberProtector phones;
    private final RequestMappingHandlerMapping mappings;

    @Autowired
    ApiConventionsIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            PhoneNumberProtector phones,
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
        this.phones = phones;
        this.mappings = mappings;
        this.mockMvc = mockMvc;
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * The no-bare-array rule (docs/api/conventions.md section 4) for every GET route: none returns a
     * JSON array at the top level. The gate device sync feed is the one listed exception.
     */
    @Test
    void noGetRouteReturnsABareArray() {
        List<String> bare = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            if (!info.getMethodsCondition().getMethods().contains(RequestMethod.GET)) {
                return;
            }
            if (!method.getBeanType().getPackageName().startsWith("com.societix")) {
                // The OpenAPI contract (SOC-7) is served by a library as bytes; its body is a JSON object.
                return;
            }
            Type type = method.getMethod().getGenericReturnType();
            if (type instanceof ParameterizedType parameterized && parameterized.getRawType() == ResponseEntity.class) {
                type = parameterized.getActualTypeArguments()[0];
            }
            Class<?> raw = type instanceof ParameterizedType parameterized
                    ? (Class<?>) parameterized.getRawType()
                    : type instanceof Class<?> plain ? plain : Object.class;
            if (raw.isArray() || Collection.class.isAssignableFrom(raw)) {
                bare.add(String.join(",", info.getPatternValues()));
            }
        });
        assertThat(bare).containsExactly("/api/v1/gate/sync");
    }

    /** AC 1: membership and audit-log lists are {items, nextCursor} pages, never bare arrays. */
    @Test
    void membershipAndAuditListsArePagedWithACursor() throws Exception {
        Fixture fixture = fixture();
        RequestPostProcessor secretary = actor(fixture.tenant(), fixture.maker(), "SECRETARY");

        JsonNode first = json(mockMvc.perform(get("/api/v1/memberships").param("limit", "1").with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty()));
        JsonNode second = json(mockMvc.perform(get("/api/v1/memberships")
                        .param("limit", "1")
                        .param("cursor", first.get("nextCursor").asText())
                        .with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1)));
        assertThat(second.get("items").get(0).get("membershipId"))
                .isNotEqualTo(first.get("items").get(0).get("membershipId"));
        mockMvc.perform(get("/api/v1/memberships")
                        .param("limit", "1")
                        .param("cursor", second.get("nextCursor").asText())
                        .with(secretary))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        mockMvc.perform(get("/api/v1/membership-requests/pending").with(secretary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());
        mockMvc.perform(get("/api/v1/memberships").param("limit", "101").with(secretary))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));

        requestPayout(fixture, "audit-a").andExpect(status().isCreated());
        requestPayout(fixture, "audit-b").andExpect(status().isCreated());
        RequestPostProcessor auditor = actor(fixture.tenant(), fixture.maker(), "AUDITOR");
        JsonNode audit = json(mockMvc.perform(get("/api/v1/audit-log").param("limit", "2").with(auditor))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty()));
        mockMvc.perform(get("/api/v1/audit-log").param("cursor", audit.get("nextCursor").asText()).with(auditor))
                .andExpect(jsonPath("$.items[0].position").value(3));
    }

    /** AC 2: every problem has a catalogue code and the request's trace ID. */
    @Test
    void problemResponsesCarryACatalogueCodeAndTheTraceId() throws Exception {
        Fixture fixture = fixture();
        RequestPostProcessor treasurer = actor(fixture.tenant(), fixture.maker(), "TREASURER");

        MvcResult missing = mockMvc.perform(get("/api/v1/payouts-that-do-not-exist").with(treasurer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND"))
                .andReturn();
        assertThat(json(missing).get("traceId").asText())
                .isNotBlank()
                .isEqualTo(missing.getResponse().getHeader("X-Trace-Id"));

        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", UUID.randomUUID())
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
                        .header("Idempotency-Key", "no-version")
                        .header("If-Match", "0"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Trace-Id", traceId))
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PAYOUT"))
                .andExpect(jsonPath("$.traceId").value(traceId));

        mockMvc.perform(put("/api/v1/payouts").with(treasurer))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("SOC-405-METHOD-NOT-ALLOWED"));
        mockMvc.perform(get("/api/v1/vendors/{id}", "not-a-uuid").with(treasurer))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.errors[0].field").value("vendorId"));
        mockMvc.perform(post("/api/v1/payouts")
                        .with(treasurer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payoutBody(fixture.vendor())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    /** AC 3: a replayed command returns the original status and body, not the current state. */
    @Test
    void aReplayedCommandReturnsTheOriginalStatusAndBody() throws Exception {
        Fixture fixture = fixture();
        MvcResult created = requestPayout(fixture, "replay-create").andExpect(status().isCreated()).andReturn();
        String location = created.getResponse().getHeader("Location");
        assertThat(location).startsWith("/api/v1/payouts/");
        MvcResult replayed = requestPayout(fixture, "replay-create")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", location))
                .andReturn();
        assertThat(json(replayed)).isEqualTo(json(created));
        UUID payoutId = UUID.fromString(json(created).get("id").asText());

        JsonNode approved = json(approve(fixture, payoutId, "replay-approve", "0")
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.version").value(1)));
        execute(fixture, payoutId, "replay-execute", "1").andExpect(status().isAccepted());

        // The payout is SUBMITTED now, but the approval replay still answers what the approval answered.
        assertThat(json(approve(fixture, payoutId, "replay-approve", "0")
                        .andExpect(status().isOk())
                        .andExpect(header().string("Idempotent-Replayed", "true"))))
                .isEqualTo(approved);
        assertThat(count(fixture.tenant(), "vendor_payout", "true")).isEqualTo(1);
        assertThat(count(fixture.tenant(), "idempotency_record", "true")).isEqualTo(3);

        mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "replay-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payoutBody(fixture.vendor()).replace("100000", "200000")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));
        mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.checker(), "TREASURER"))
                        .header("Idempotency-Key", "replay-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payoutBody(fixture.vendor())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-IDEMPOTENCY-CONFLICT"));

        // Stored responses are per society: the same key in another society is a new command.
        Fixture other = fixture();
        requestPayout(other, "replay-create")
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replayed"));
        assertThat(count(other.tenant(), "idempotency_record", "true")).isEqualTo(1);
    }

    /** AC 4: a field the endpoint does not define is rejected (docs/api/conventions.md section 8). */
    @Test
    void unknownJsonFieldsAreRejected() throws Exception {
        Fixture fixture = fixture();
        mockMvc.perform(post("/api/v1/payouts")
                        .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                        .header("Idempotency-Key", "unknown-field")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payoutBody(fixture.vendor()).replace("{", "{\"vendorReference\": \"vendor-42\",")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"))
                .andExpect(jsonPath("$.errors[0].field").value("vendorReference"))
                .andExpect(jsonPath("$.errors[0].message").value("unknown field"));
        assertThat(count(fixture.tenant(), "vendor_payout", "true")).isZero();
    }

    /** AC 5: state-changing commands take a version and answer 409 STALE-VERSION when it is old. */
    @Test
    void staleVersionsAreRejected() throws Exception {
        Fixture fixture = fixture();
        UUID payoutId = UUID.fromString(json(requestPayout(fixture, "stale-payout")).get("id").asText());
        approve(fixture, payoutId, "stale-approve", "3")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("Idempotency-Key", "no-if-match"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION"));
        approve(fixture, payoutId, "fresh-approve", "W/\"0\"").andExpect(status().isOk());

        RequestPostProcessor secretary = actor(fixture.tenant(), fixture.maker(), "SECRETARY");
        mockMvc.perform(put("/api/v1/memberships/{id}/roles", fixture.checkerMembership())
                        .with(secretary)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roles\": [\"OWNER\"], \"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        mockMvc.perform(put("/api/v1/memberships/{id}/suspension", fixture.checkerMembership())
                        .with(secretary)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspended\": true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("expectedVersion"));
        assertThat(inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                        "select status || ':' || authorization_version from society_membership where id = ?",
                        String.class,
                        fixture.checkerMembership())))
                .isEqualTo("APPROVED:1");

        UUID revision = inTenant(fixture.tenant(), () -> jdbcTemplate.queryForObject(
                "select id from vendor_bank_revision where vendor_id = ?", UUID.class, fixture.vendor()));
        mockMvc.perform(post("/api/v1/vendors/{id}/bank-revisions/{rid}/approve", fixture.vendor(), revision)
                        .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                        .header("If-Match", "\"7\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
    }

    private ResultActions requestPayout(Fixture fixture, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts")
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(payoutBody(fixture.vendor())));
    }

    private ResultActions approve(Fixture fixture, UUID payoutId, String key, String ifMatch) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/approve", payoutId)
                .with(actor(fixture.tenant(), fixture.checker(), "COMMITTEE_MEMBER"))
                .header("Idempotency-Key", key)
                .header("If-Match", ifMatch));
    }

    private ResultActions execute(Fixture fixture, UUID payoutId, String key, String ifMatch) throws Exception {
        return mockMvc.perform(post("/api/v1/payouts/{id}/execute", payoutId)
                .with(actor(fixture.tenant(), fixture.maker(), "TREASURER"))
                .header("Idempotency-Key", key)
                .header("If-Match", ifMatch));
    }

    private static String payoutBody(UUID vendorId) {
        return """
                {"vendorId": "%s", "payoutDate": "2026-11-23", "baseAmountMinor": 100000,
                 "gstInputTaxMinor": 18000, "tdsWithheldMinor": 2000}
                """.formatted(vendorId);
    }

    private Fixture fixture() {
        Society society = onboarding.onboard(new CreateSocietyRequest(
                "Conventions Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"));
        UUID tenant = society.getId();
        // Onboarding generates the society's accounting periods (SOC-100); add one only if it made none.
        inTenant(tenant, () -> jdbcTemplate.update(
                "insert into accounting_period(tenant_id, starts_on, ends_on) select ?, '2026-04-01', '2027-03-31' "
                        + "where not exists (select 1 from accounting_period where tenant_id = ?)",
                tenant, tenant));
        UUID vendor = inTenant(tenant, () -> VendorTestData.vendorWithBankAccount(jdbcTemplate, tenant, "Sparkle"));
        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        member(tenant, maker);
        UUID checkerMembership = member(tenant, checker);
        member(tenant, third);
        return new Fixture(tenant, maker, checker, checkerMembership, vendor);
    }

    /** An approved member with authorization version 1, so the SOC-12 filter accepts the token. */
    private UUID member(UUID tenantId, UUID userId) {
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId,
                "conventions-it-" + userId,
                phones.encrypt("+919876543210"));
        UUID membershipId = UUID.randomUUID();
        inTenant(tenantId, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, display_name, membership_type, status, "
                        + "authorization_version) values (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED', 1)",
                membershipId,
                tenantId,
                userId));
        return membershipId;
    }

    private RequestPostProcessor actor(UUID tenantId, UUID userId, String role) {
        return jwt()
                .jwt(token -> token
                        .subject("conventions-it-" + userId)
                        .claim("tenantId", tenantId.toString())
                        .claim("userId", userId.toString())
                        .claim("authorizationVersion", 1)
                        .claim("roles", List.of(role)))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return json(result.andReturn());
    }

    private JsonNode json(MvcResult result) throws Exception {
        return jsonMapper.readTree(result.getResponse().getContentAsString());
    }

    private int count(UUID tenantId, String table, String predicate) {
        return inTenant(tenantId, () -> jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class));
    }

    private <T> T inTenant(UUID tenantId, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
            return work.get();
        });
    }

    private record Fixture(UUID tenant, UUID maker, UUID checker, UUID checkerMembership, UUID vendor) {}
}
