package com.societix.gate.internal;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Limits wrong worker passcodes (SOC-125). A passcode is six digits, so without a limit a signed-in
 * guard could try them all. Failed attempts are counted in Redis for the guard, the tablet and the
 * society, each over a fixed window. A tablet id is chosen by the caller, so the guard and society
 * limits are the ones that cannot be sidestepped.
 *
 * <p>An attempt takes a place in all three counts before any gate work starts, so parallel requests
 * cannot pass the limit together. The place is given back unless the attempt fails on its passcode
 * or its device key, so correct entries never use up the limit.
 */
@Component
public class WorkerPasscodeThrottle {

    static final Duration WINDOW = Duration.ofMinutes(15);

    /** Takes a place under each key. Answers 0, or the milliseconds until the full key's window ends. */
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            for i = 1, #KEYS do
              local n = redis.call('INCR', KEYS[i])
              if n == 1 then redis.call('PEXPIRE', KEYS[i], ARGV[1]) end
              if n > tonumber(ARGV[i + 1]) then
                for j = 1, i do redis.call('DECR', KEYS[j]) end
                return math.max(redis.call('PTTL', KEYS[i]), 1)
              end
            end
            return 0
            """, Long.class);
    /** Gives the places back. A count whose window has ended is left alone. */
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            for i = 1, #KEYS do
              local n = tonumber(redis.call('GET', KEYS[i]))
              if n and n > 0 then redis.call('DECR', KEYS[i]) end
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final int perGuard;
    private final int perDevice;
    private final int perSociety;

    WorkerPasscodeThrottle(StringRedisTemplate redis,
            @Value("${societix.gate.passcode-attempts.per-guard:5}") int perGuard,
            @Value("${societix.gate.passcode-attempts.per-device:10}") int perDevice,
            @Value("${societix.gate.passcode-attempts.per-society:50}") int perSociety) {
        if (perGuard < 1 || perDevice < 1 || perSociety < 1) {
            throw new IllegalArgumentException("Worker passcode attempt limits must be positive");
        }
        this.redis = redis;
        this.perGuard = perGuard;
        this.perDevice = perDevice;
        this.perSociety = perSociety;
    }

    /**
     * Runs one passcode entry under the limits. Refuses with {@link TooManyPasscodeAttemptsException}
     * before {@code entry} runs when the guard, the tablet or the society has used up its failed attempts.
     */
    public <T> T attempt(UUID tenant, UUID guard, UUID device, Supplier<T> entry) {
        // The guard comes first, so one guard at their limit stops using up the society's.
        List<String> keys = List.of(key(tenant, "guard", guard), key(tenant, "device", device),
                "societix:ratelimit:worker-passcode:" + tenant + ":society");
        reserve(keys);
        try {
            T result = entry.get();
            release(keys);
            return result;
        } catch (RuntimeException exception) {
            if (!(exception instanceof PasscodeRejectedException || exception instanceof AccessDeniedException)) {
                release(keys);
            }
            throw exception;
        }
    }

    private void reserve(List<String> keys) {
        Long retryAfterMillis;
        try {
            retryAfterMillis = redis.execute(RESERVE, keys, Long.toString(WINDOW.toMillis()),
                    Integer.toString(perGuard), Integer.toString(perDevice), Integer.toString(perSociety));
        } catch (DataAccessException exception) {
            // Without the counts nothing limits guessing, so no passcode is checked.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Passcode entry is temporarily unavailable", exception);
        }
        if (retryAfterMillis == null || retryAfterMillis > 0) {
            throw new TooManyPasscodeAttemptsException(
                    retryAfterMillis == null ? WINDOW : Duration.ofMillis(retryAfterMillis));
        }
    }

    private void release(List<String> keys) {
        try {
            redis.execute(RELEASE, keys);
        } catch (DataAccessException _) {
            // The place stays taken until its window ends, which only makes the limit stricter.
        }
    }

    private static String key(UUID tenant, String kind, UUID id) {
        return "societix:ratelimit:worker-passcode:" + tenant + ":" + kind + ":" + id;
    }
}
