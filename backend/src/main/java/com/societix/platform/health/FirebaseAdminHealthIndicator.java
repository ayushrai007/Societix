package com.societix.platform.health;

import com.google.firebase.FirebaseApp;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Readiness: Firebase Admin is initialised, so membership approvals can set token claims (SOC-43).
 * Without it every membership change answers 503. An environment that deliberately runs without
 * Firebase Admin sets {@code societix.health.firebase-admin-required=false}.
 */
@Component("firebaseAdmin")
class FirebaseAdminHealthIndicator implements HealthIndicator {

    private final ObjectProvider<FirebaseApp> firebaseApp;
    private final boolean required;

    FirebaseAdminHealthIndicator(
            ObjectProvider<FirebaseApp> firebaseApp,
            @Value("${societix.health.firebase-admin-required:true}") boolean required) {
        this.firebaseApp = firebaseApp;
        this.required = required;
    }

    @Override
    public Health health() {
        if (firebaseApp.getIfAvailable() != null) {
            return Health.up().build();
        }
        Health.Builder health = required ? Health.down() : Health.up();
        return health.withDetail("firebaseAdmin", "not configured").withDetail("required", required).build();
    }
}
