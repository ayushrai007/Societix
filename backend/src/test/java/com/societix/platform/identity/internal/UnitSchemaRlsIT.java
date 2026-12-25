package com.societix.platform.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.TestcontainersConfiguration;
import com.societix.platform.society.api.CreateSocietyRequest;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class UnitSchemaRlsIT {

    private final JdbcTemplate jdbc;
    private final SocietyOnboardingService societies;
    private final TransactionTemplate transactions;

    @Autowired
    UnitSchemaRlsIT(JdbcTemplate jdbc, SocietyOnboardingService societies,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.societies = societies;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Test
    void unitApplicationAndOccupancyTablesAreForcedRlsAndIsolateSocieties() {
        Fixture tenantA = fixture("A");
        Fixture tenantB = fixture("B");

        Integer[] crossTenantResults = transactions.execute(status -> {
            setTenant(tenantA.societyId());
            return new Integer[] {
                count("society_unit", tenantB.unitId()),
                jdbc.update("UPDATE society_unit SET unit_label = 'tampered' WHERE tenant_id = ? AND id = ?",
                        tenantB.societyId(), tenantB.unitId()),
                count("unit_application", tenantB.membershipId()),
                jdbc.update("UPDATE unit_application SET relationship = 'TENANT' WHERE tenant_id = ? AND membership_id = ?",
                        tenantB.societyId(), tenantB.membershipId()),
                count("unit_occupancy", tenantB.membershipId()),
                jdbc.update("UPDATE unit_occupancy SET ended_at = now() WHERE tenant_id = ? AND membership_id = ?",
                        tenantB.societyId(), tenantB.membershipId())
            };
        });
        assertThat(crossTenantResults).containsExactly(0, 0, 0, 0, 0, 0);

        Integer[] ownTenantResults = transactions.execute(status -> {
            setTenant(tenantA.societyId());
            return new Integer[] {
                count("society_unit", tenantA.unitId()),
                count("unit_application", tenantA.membershipId()),
                count("unit_occupancy", tenantA.membershipId())
            };
        });
        assertThat(ownTenantResults).containsExactly(1, 1, 1);

        Integer[] unboundResults = transactions.execute(status -> new Integer[] {
            count("society_unit", tenantA.unitId()),
            count("unit_application", tenantA.membershipId()),
            count("unit_occupancy", tenantA.membershipId())
        });
        assertThat(unboundResults).containsExactly(0, 0, 0);

        for (String table : new String[] {"society_unit", "unit_application", "unit_occupancy"}) {
            assertThat(jdbc.queryForObject("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class "
                    + "WHERE relname = ? AND relnamespace = current_schema()::regnamespace",
                    Boolean.class, table)).isTrue();
        }
    }

    @Test
    void runtimeRoleRejectsForeignTenantInsertsAndCrossSocietyReferences() {
        Fixture tenantA = fixture("insert-A");
        Fixture tenantB = fixture("insert-B");

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                    setTenant(tenantA.societyId());
                    jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label) VALUES (?, ?, ?)",
                            UUID.randomUUID(), tenantB.societyId(), "FOREIGN-TENANT");
                }))
                .isInstanceOf(DataAccessException.class)
                .satisfies(exception -> assertSqlState(exception, "42501"));

        UUID additionalMembershipId = createMembership(tenantA.societyId());
        assertSqlState("23503", () -> transactions.executeWithoutResult(status -> {
                    setTenant(tenantA.societyId());
                    jdbc.update("""
                            INSERT INTO unit_application (id, tenant_id, membership_id, unit_id, relationship)
                            VALUES (?, ?, ?, ?, 'OWNER')
                            """,
                            UUID.randomUUID(), tenantA.societyId(), tenantB.membershipId(), tenantA.unitId());
                }));

        assertSqlState("23503", () -> transactions.executeWithoutResult(status -> {
                    setTenant(tenantA.societyId());
                    jdbc.update("""
                            INSERT INTO unit_occupancy (id, tenant_id, unit_id, membership_id, relationship)
                            VALUES (?, ?, ?, ?, 'OWNER_RESIDENT')
                            """,
                            UUID.randomUUID(), tenantA.societyId(), tenantB.unitId(), additionalMembershipId);
                }));
    }

    @Test
    void unitLabelsAreUniqueWithinSocietyAndReusableAcrossSocieties() {
        Fixture tenantA = fixture("label-A");
        Fixture tenantB = fixture("label-B");

        insertUnit(tenantA.societyId(), "SHARED-LABEL");
        assertSqlState("23505", () -> insertUnit(tenantA.societyId(), "SHARED-LABEL"));

        Integer insertedForTenantB = transactions.execute(status -> {
            setTenant(tenantB.societyId());
            return jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label) VALUES (?, ?, ?)",
                    UUID.randomUUID(), tenantB.societyId(), "SHARED-LABEL");
        });
        assertThat(insertedForTenantB).isEqualTo(1);
    }

    @Test
    void carpetAreaConstraintsRejectNaNValues() {
        Fixture tenant = fixture("nan-area");

        assertSqlState("23514", () -> transactions.executeWithoutResult(status -> {
                    setTenant(tenant.societyId());
                    jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label, carpet_area_sqft) "
                                    + "VALUES (?, ?, ?, 'NaN')",
                            UUID.randomUUID(), tenant.societyId(), "NAN-UNIT");
                }));

        UUID pendingMembershipId = createMembership(tenant.societyId());
        assertSqlState("23514", () -> transactions.executeWithoutResult(status -> {
                    setTenant(tenant.societyId());
                    jdbc.update("""
                            INSERT INTO unit_application (id, tenant_id, membership_id, proposed_unit_label,
                                    proposed_carpet_area_sqft, relationship)
                            VALUES (?, ?, ?, 'NAN-PROPOSAL', 'NaN', 'OWNER')
                            """,
                            UUID.randomUUID(), tenant.societyId(), pendingMembershipId);
                }));
    }

    @Test
    void unitAndProposedCarpetAreasMustBePositiveWhenProvided() {
        Fixture tenant = fixture("invalid-area");

        for (BigDecimal area : new BigDecimal[] {BigDecimal.ZERO, BigDecimal.valueOf(-1)}) {
            assertSqlState("23514", () -> insertUnit(tenant.societyId(), "INVALID-" + UUID.randomUUID(), area));

            UUID pendingMembershipId = createMembership(tenant.societyId());
            assertSqlState("23514", () -> transactions.executeWithoutResult(status -> {
                        setTenant(tenant.societyId());
                        jdbc.update("""
                                INSERT INTO unit_application (id, tenant_id, membership_id, proposed_unit_label,
                                        proposed_carpet_area_sqft, relationship)
                                VALUES (?, ?, ?, ?, ?, 'OWNER')
                                """,
                                UUID.randomUUID(), tenant.societyId(), pendingMembershipId,
                                "INVALID-PROPOSAL-" + UUID.randomUUID(), area);
                    }));
        }
    }

    private void insertUnit(UUID societyId, String label) {
        insertUnit(societyId, label, null);
    }

    private void insertUnit(UUID societyId, String label, BigDecimal area) {
        transactions.executeWithoutResult(status -> {
            setTenant(societyId);
            jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label, carpet_area_sqft) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID(), societyId, label, area);
        });
    }

    private void assertSqlState(Throwable exception, String expectedSqlState) {
        SQLException sqlException = (SQLException) exception.getCause();
        assertThat(sqlException.getSQLState()).isEqualTo(expectedSqlState);
    }

    private void assertSqlState(String expectedSqlState, Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOf(DataAccessException.class)
                .satisfies(exception -> assertSqlState(exception, expectedSqlState));
    }

    private Fixture fixture(String suffix) {
        UUID societyId = societies.onboard(new CreateSocietyRequest(
                "Unit schema " + suffix + " " + UUID.randomUUID(), "Test Road", "MH")).getId();
        UUID identityId = UUID.randomUUID();
        UUID membershipId = UUID.randomUUID();
        UUID unitId = UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            setTenant(societyId);
            jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                    identityId, "unit-schema-" + UUID.randomUUID(), new byte[] {1});
            jdbc.update("INSERT INTO society_membership (id, tenant_id, identity_id, display_name, membership_type, status) VALUES (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED')",
                    membershipId, societyId, identityId);
            jdbc.update("INSERT INTO society_unit (id, tenant_id, unit_label) VALUES (?, ?, ?)",
                    unitId, societyId, "A-" + suffix);
            jdbc.update("INSERT INTO unit_application (id, tenant_id, membership_id, unit_id, relationship) VALUES (?, ?, ?, ?, 'OWNER')",
                    UUID.randomUUID(), societyId, membershipId, unitId);
            jdbc.update("INSERT INTO unit_occupancy (id, tenant_id, unit_id, membership_id, relationship) VALUES (?, ?, ?, ?, 'OWNER_RESIDENT')",
                    UUID.randomUUID(), societyId, unitId, membershipId);
        });
        return new Fixture(societyId, unitId, membershipId);
    }

    private UUID createMembership(UUID societyId) {
        UUID identityId = UUID.randomUUID();
        UUID membershipId = UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            setTenant(societyId);
            jdbc.update("INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                    identityId, "unit-schema-extra-" + UUID.randomUUID(), new byte[] {1});
            jdbc.update("INSERT INTO society_membership (id, tenant_id, identity_id, display_name, membership_type, status) "
                            + "VALUES (?, ?, ?, 'Test Member', 'RESIDENT', 'APPROVED')",
                    membershipId, societyId, identityId);
        });
        return membershipId;
    }

    private int count(String table, UUID id) {
        String column = table.equals("society_unit") ? "id" : "membership_id";
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?",
                Integer.class, id);
    }

    private void setTenant(UUID societyId) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, societyId.toString());
    }

    private record Fixture(UUID societyId, UUID unitId, UUID membershipId) {}
}
