package com.societix.platform.idempotency;

import com.societix.platform.BadRequestException;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.identity.domain.TenantSql;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs a command once per {@code Idempotency-Key} and stores its first successful response in
 * {@code idempotency_record}, in the same transaction as the business change (SOC-50).
 *
 * <ul>
 *   <li>Same key, same caller and request: the original status, body and {@code Location} header come
 *       back, and the command does not run again. The response has {@code Idempotent-Replayed: true}.
 *   <li>Same key, another caller or request: {@code 409 SOC-409-IDEMPOTENCY-CONFLICT}.
 *   <li>A command that fails stores nothing, so the key can be used again.
 * </ul>
 */
@Component
public class IdempotentCommands {

    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;
    private final JsonMapper jsonMapper;

    public IdempotentCommands(JdbcTemplate jdbcTemplate, TenantSql tenantSql, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
        this.jsonMapper = jsonMapper;
    }

    /** Thrown for a key reused with a different request; module handlers answer it with the catalogue code. */
    public static final class ConflictException extends RuntimeException {
        public ConflictException() {
            super("The Idempotency-Key is already used for another request");
        }

        public ProblemCode code() {
            return ProblemCode.IDEMPOTENCY_CONFLICT;
        }
    }

    /**
     * @param scope the operation, such as {@code POST /api/v1/payouts}
     * @param request what makes two requests the same: the caller, path variables and body
     * @param bodyType the response body type, used to read a stored response back
     */
    @Transactional
    public <T> ResponseEntity<T> run(
            UUID tenantId,
            String scope,
            String idempotencyKey,
            List<?> request,
            Class<T> bodyType,
            Supplier<ResponseEntity<T>> command) {
        return run(tenantId, scope, idempotencyKey, request, bodyType, () -> {}, command);
    }

    /**
     * As {@link #run(UUID, String, String, List, Class, Supplier)}, with a check that runs under the key's
     * lock before a stored response is replayed. The check throws when the stored response no longer
     * holds, such as an approval that a later change revoked, so the caller gets that error, not the
     * old success.
     */
    @Transactional
    public <T> ResponseEntity<T> run(
            UUID tenantId,
            String scope,
            String idempotencyKey,
            List<?> request,
            Class<T> bodyType,
            Runnable beforeReplay,
            Supplier<ResponseEntity<T>> command) {
        String key = key(idempotencyKey);
        tenantSql.setTenant(tenantId);
        byte[] hash = hash(scope, request);
        jdbcTemplate.queryForObject(
                "SELECT pg_advisory_xact_lock(hashtextextended(? || ':' || ? || ':' || ?, 0))",
                Object.class,
                tenantId.toString(),
                scope,
                key);
        var stored = jdbcTemplate.query(
                "SELECT request_hash, response_status, response_body::text AS body, response_location "
                        + "FROM idempotency_record "
                        + "WHERE scope = ? AND idempotency_key = ?",
                (row, index) -> new Stored(row.getBytes("request_hash"), row.getInt("response_status"),
                        row.getString("body"), row.getString("response_location")),
                scope,
                key);
        if (!stored.isEmpty()) {
            Stored original = stored.getFirst();
            if (!MessageDigest.isEqual(original.hash(), hash)) {
                throw new ConflictException();
            }
            beforeReplay.run();
            ResponseEntity.BodyBuilder replay = ResponseEntity.status(original.status()).header(REPLAYED_HEADER, "true");
            if (original.location() != null) {
                replay.location(URI.create(original.location()));
            }
            return replay.body(jsonMapper.readValue(original.body(), bodyType));
        }
        ResponseEntity<T> response = command.get();
        if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
            jdbcTemplate.update(
                    "INSERT INTO idempotency_record (tenant_id, scope, idempotency_key, request_hash, "
                            + "response_status, response_body, response_location) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)",
                    tenantId,
                    scope,
                    key,
                    hash,
                    response.getStatusCode().value(),
                    jsonMapper.writeValueAsString(response.getBody()),
                    response.getHeaders().getLocation() == null ? null : response.getHeaders().getLocation().toString());
        }
        return response;
    }

    private record Stored(byte[] hash, int status, String body, String location) {}

    private byte[] hash(String scope, List<?> request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(scope.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(jsonMapper.writeValueAsBytes(request));
            return digest.digest();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String key(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw new BadRequestException(
                    "Validation failed", "Idempotency-Key must contain between 1 and 200 characters", null);
        }
        return value.trim();
    }
}
