package com.societix.platform.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.firebase.FirebaseApp;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Status;

/** SOC-43: the readiness indicators report DOWN for the cases a running database cannot show. */
class HealthIndicatorsTest {

    @Test
    void aPendingMigrationIsDown() {
        Flyway flyway = mock(Flyway.class);
        MigrationInfoService info = mock(MigrationInfoService.class);
        when(flyway.info()).thenReturn(info);
        when(info.pending()).thenReturn(new MigrationInfo[] {mock(MigrationInfo.class)});
        when(info.all()).thenReturn(new MigrationInfo[0]);

        assertThat(new MigrationsHealthIndicator(flyway).health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void firebaseAdminIsDownOnlyWhenRequiredAndMissing() {
        ObjectProvider<FirebaseApp> missing = mock(ObjectProvider.class);
        ObjectProvider<FirebaseApp> present = mock(ObjectProvider.class);
        when(present.getIfAvailable()).thenReturn(mock(FirebaseApp.class));

        assertThat(new FirebaseAdminHealthIndicator(missing, true).health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(new FirebaseAdminHealthIndicator(missing, false).health().getStatus()).isEqualTo(Status.UP);
        assertThat(new FirebaseAdminHealthIndicator(present, true).health().getStatus()).isEqualTo(Status.UP);
    }
}
