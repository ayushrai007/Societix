package com.societix;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.societix.platform.identity.domain.Role;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A reusable society for unit-scoped authorization tests (SOC-19). Unit A-1204 is co-owned by
 * {@link #owner} (60%, lives there) and {@link #coOwner} (40%, lives elsewhere); {@link #tenant} rents
 * it; {@link #exTenant} rented it until {@link #EX_TENANT_LEFT}; {@link #unrelated} lives in A-1205;
 * {@link #guard} is a security guard. Every later {@code /me/units/{unitId}/...} endpoint can build
 * one of these and check each member against the matrix in docs/api/authorization.md.
 */
public final class UnitScopeFixture {

    public static final LocalDate EX_TENANT_LEFT = LocalDate.of(2026, 1, 1);

    public final UUID society;
    public final UUID unit;
    public final UUID otherUnit;
    public final Member owner;
    public final Member coOwner;
    public final Member tenant;
    public final Member exTenant;
    public final Member unrelated;
    public final Member guard;

    /** A member's ids and a token that the request filter accepts as current. */
    public record Member(UUID membershipId, UUID identityId, String firebaseUid, Role role) {

        public RequestPostProcessor token(UUID society) {
            return jwt().jwt(token -> token
                            .subject(firebaseUid)
                            .claim("userId", identityId.toString())
                            .claim("tenantId", society.toString())
                            .claim("authorizationVersion", 0)
                            .claim("membershipAuthorizationVersion", 0)
                            .claim("roles", List.of(role.name())))
                    .authorities(new SimpleGrantedAuthority(role.authority()));
        }
    }

    public UnitScopeFixture(
            SocietyOnboardingService onboarding, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        this.society = onboarding.onboard(new CreateSocietyRequest(
                        "Unit Scope " + UUID.randomUUID(), "1 Scope Road, Pune", "MH"))
                .getId();
        this.unit = UUID.randomUUID();
        this.otherUnit = UUID.randomUUID();
        this.owner = member(jdbc, transactions, "RESIDENT", Role.OWNER);
        this.coOwner = member(jdbc, transactions, "RESIDENT", Role.OWNER);
        this.tenant = member(jdbc, transactions, "RESIDENT", Role.TENANT);
        this.exTenant = member(jdbc, transactions, "RESIDENT", Role.TENANT);
        this.unrelated = member(jdbc, transactions, "RESIDENT", Role.OWNER);
        this.guard = member(jdbc, transactions, "SECURITY_GUARD", Role.GUARD);
        transactions.executeWithoutResult(status -> {
            bind(jdbc);
            jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label) VALUES (?, ?, 'A-1204'), (?, ?, 'A-1205')",
                    unit, society, otherUnit, society);
            ownership(jdbc, unit, owner, 6000);
            ownership(jdbc, unit, coOwner, 4000);
            ownership(jdbc, otherUnit, unrelated, 10000);
            stay(jdbc, unit, owner, "OWNER_RESIDENT", LocalDate.of(2026, 1, 1), null);
            stay(jdbc, unit, tenant, "TENANT", LocalDate.of(2026, 1, 1), null);
            stay(jdbc, unit, exTenant, "TENANT", LocalDate.of(2025, 1, 1), EX_TENANT_LEFT);
            stay(jdbc, otherUnit, unrelated, "OWNER_RESIDENT", LocalDate.of(2026, 1, 1), null);
        });
    }

    private Member member(JdbcTemplate jdbc, TransactionTemplate transactions, String type, Role role) {
        UUID identity = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        String uid = "unit-scope-" + identity;
        jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, decode('00', 'hex'))",
                identity, uid);
        transactions.executeWithoutResult(status -> {
            bind(jdbc);
            jdbc.update("INSERT INTO society_membership (id, tenant_id, identity_id, membership_type, status, roles) "
                            + "VALUES (?, ?, ?, ?, 'APPROVED', jsonb_build_array(?::text))",
                    membership, society, identity, type, role.name());
        });
        return new Member(membership, identity, uid, role);
    }

    private void ownership(JdbcTemplate jdbc, UUID unitId, Member member, int share) {
        jdbc.update("INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on) "
                        + "VALUES (?, ?, ?, ?, ?, DATE '2026-01-01')",
                UUID.randomUUID(), society, unitId, member.membershipId(), share);
    }

    private void stay(JdbcTemplate jdbc, UUID unitId, Member member, String relationship, LocalDate in, LocalDate out) {
        jdbc.update("INSERT INTO unit_occupancy (id, tenant_id, unit_id, membership_id, relationship, moved_in_on, "
                        + "moved_out_on, started_at, ended_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?::date, ?::date)",
                UUID.randomUUID(), society, unitId, member.membershipId(), relationship, in, out, in, out);
    }

    private void bind(JdbcTemplate jdbc) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
    }
}
