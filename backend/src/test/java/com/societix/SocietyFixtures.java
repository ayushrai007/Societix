package com.societix;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Societies, members and signed-in requests for SOC-164 integration tests.
 *
 * <p>A member's request token is built from the member's current database row, so after a role change
 * {@link #as(Member)} carries the new roles and authorization version, while
 * {@link #asOf(Member, long, String...)} replays an older token.
 */
final class SocietyFixtures {

    private final SocietyOnboardingService onboarding;
    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactions;

    SocietyFixtures(
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.onboarding = onboarding;
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record Member(UUID tenant, UUID userId, UUID membershipId) {

        String firebaseUid() {
            return "soc164-it-" + userId;
        }
    }

    UUID society() {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Handover Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH"))
                .getId();
    }

    /** A society in the given IANA time zone (SOC-23). */
    UUID society(String timezone) {
        return onboarding.onboard(new CreateSocietyRequest(
                        "Zoned Test Society " + UUID.randomUUID(), "1 Test Road, Pune", "MH", null, timezone))
                .getId();
    }

    /** An approved resident member with the given roles and authorization version 1. */
    Member member(UUID tenant, String... roles) {
        return memberOfType(tenant, "RESIDENT", roles);
    }

    Member memberOfType(UUID tenant, String membershipType, String... roles) {
        UUID userId = UUID.randomUUID();
        UUID membershipId = UUID.randomUUID();
        Member member = new Member(tenant, userId, membershipId);
        jdbcTemplate.update(
                "insert into identity_account (id, firebase_uid, phone_number_cipher) values (?, ?, ?)",
                userId,
                member.firebaseUid(),
                new byte[] {1});
        inTenant(tenant, () -> jdbcTemplate.update(
                "insert into society_membership (id, tenant_id, identity_id, membership_type, status, roles, "
                        + "authorization_version) values (?, ?, ?, ?, 'APPROVED', ?::jsonb, 1)",
                membershipId,
                tenant,
                userId,
                membershipType,
                json(List.of(roles))));
        return member;
    }

    /** A request signed in as the member with its current roles and authorization version. */
    RequestPostProcessor as(Member member) {
        Map<String, Object> row = inTenant(member.tenant(), () -> jdbcTemplate.queryForMap(
                "select roles::text as roles, authorization_version from society_membership where id = ?",
                member.membershipId()));
        return asOf(member, ((Number) row.get("authorization_version")).longValue(), roles(row.get("roles").toString())
                .toArray(String[]::new));
    }

    /** A request signed in with a token that carries exactly these roles and this version. */
    RequestPostProcessor asOf(Member member, long authorizationVersion, String... roles) {
        return jwt()
                .jwt(token -> token
                        .subject(member.firebaseUid())
                        .claim("tenantId", member.tenant().toString())
                        .claim("userId", member.userId().toString())
                        .claim("authorizationVersion", authorizationVersion)
                        .claim("roles", List.of(roles)))
                .authorities(Arrays.stream(roles)
                        .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                        .toList());
    }

    List<String> rolesOf(Member member) {
        return roles(inTenant(member.tenant(), () -> jdbcTemplate.queryForObject(
                "select roles::text from society_membership where id = ?", String.class, member.membershipId())));
    }

    long versionOf(Member member) {
        return inTenant(member.tenant(), () -> jdbcTemplate.queryForObject(
                "select authorization_version from society_membership where id = ?", Long.class, member.membershipId()));
    }

    /** The row's current SOC-50 version, or 0 when this society cannot see the row. */
    long rowVersion(Object tenant, String table, UUID id) {
        return inTenant(tenant, () -> jdbcTemplate.queryForList(
                        "select version from " + table + " where id = ?", Long.class, id)
                .stream().findFirst().orElse(0L));
    }

    int count(Object tenant, String table, String predicate, Object... arguments) {
        return inTenant(tenant, () -> jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + predicate, Integer.class, arguments));
    }

    /** Runs work in a transaction bound to {@code tenant}; null or a non-UUID binds no valid society. */
    <T> T inTenant(Object tenant, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbcTemplate.queryForObject(
                    "select set_config('app.tenant_id', ?, true)", String.class, tenant == null ? "" : tenant.toString());
            return work.get();
        });
    }

    JsonNode read(String json) {
        return jsonMapper.readTree(json);
    }

    String json(Object value) {
        return jsonMapper.writeValueAsString(value);
    }

    private List<String> roles(String json) {
        List<String> roles = new java.util.ArrayList<>();
        jsonMapper.readTree(json).forEach(role -> roles.add(role.asString()));
        return roles.stream().sorted().toList();
    }
}
