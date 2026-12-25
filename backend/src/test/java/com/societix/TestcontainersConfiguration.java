package com.societix;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Supplies a real PostgreSQL 18 (with pgvector) container for tests that start the application
 * context, set up with the same three roles as docker-compose.yml.
 *
 * <ul>
 *   <li>The container's own user is the owner role. It is a superuser, owns the schema and is
 *       used only by Flyway to run the migrations.</li>
 *   <li>{@link #APP_RUNTIME_ROLE} is created by the repository's
 *       {@code infra/postgres/initdb/10-create-app-runtime-role.sh}. It is not a superuser and
 *       cannot bypass row-level security. The application's datasource connects as this role,
 *       so tests see the same RLS behaviour as the running application.</li>
 *   <li>{@code societix_outbox_queue_reader} is a no-login, narrowly privileged role used as the
 *       owner of the outbox tenant-queue function.</li>
 *   <li>{@code infra/postgres/initdb/20-create-vector-extension.sh} creates the pgvector extension as
 *       the superuser, as other environments must before V50, so a non-superuser deploy role can
 *       still run V50.</li>
 * </ul>

 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final DockerImageName POSTGRES_IMAGE =
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg18").asCompatibleSubstituteFor("postgres");

    static final String APP_RUNTIME_ROLE = "societix_app";
    private static final String APP_RUNTIME_PASSWORD = "societix_app";

    private static final String INIT_SCRIPT = "../infra/postgres/initdb/10-create-app-runtime-role.sh";
    private static final String VECTOR_SCRIPT = "../infra/postgres/initdb/20-create-vector-extension.sh";

    /** SOC-54: every MockMvc follows the Location of each 201 response it sees. */
    @Bean
    MockMvcBuilderCustomizer followCreatedLocations(ObjectProvider<MockMvc> mockMvc) {
        return builder -> builder.alwaysDo(result -> LocationFollower.follow(result, mockMvc));
    }

    @Bean
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(POSTGRES_IMAGE)
                .withEnv("APP_DB_USER", APP_RUNTIME_ROLE)
                .withEnv("APP_DB_PASSWORD", APP_RUNTIME_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(INIT_SCRIPT, 0755),
                        "/docker-entrypoint-initdb.d/10-create-app-runtime-role.sh")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(VECTOR_SCRIPT, 0755),
                        "/docker-entrypoint-initdb.d/20-create-vector-extension.sh");
    }

    @Bean
    GenericContainer<?> redisContainer() {
        return new GenericContainer<>(DockerImageName.parse("redis:8.2-alpine")).withExposedPorts(6379);
    }

    @Bean
    DynamicPropertyRegistrar testProperties(
            PostgreSQLContainer postgres, @Qualifier("redisContainer") GenericContainer<?> redis) {
        return registry -> {
            registry.add("societix.security.society-creation-enabled", () -> true);
            registry.add("societix.security.firebase.project-id", () -> "societix-test");
            registry.add("societix.security.firebase.auth-emulator-host", () -> "");
            registry.add("societix.security.firebase.admin.enabled", () -> false);
            registry.add("societix.security.metrics-enabled", () -> true);
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", () -> APP_RUNTIME_ROLE);
            registry.add("spring.datasource.password", () -> APP_RUNTIME_PASSWORD);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
            registry.add("spring.data.redis.host", redis::getHost);
            registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        };
    }
}
