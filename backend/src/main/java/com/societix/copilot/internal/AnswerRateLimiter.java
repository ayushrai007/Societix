package com.societix.copilot.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Questions per person per minute, counted in Redis the way the onboarding limits are
 * ({@code OnboardingRateLimitFilter}): one counter per identity and window, keyed by a hash of the
 * identity, that expires with the window. Every question costs a model call, so the limit protects the
 * model budget as well as the service.
 */
@Component
class AnswerRateLimiter {

    static final Duration WINDOW = Duration.ofMinutes(1);
    private static final DefaultRedisScript<Long> INCREMENT_WITH_TTL = new DefaultRedisScript<>(
            "local n = redis.call('INCR', KEYS[1]); "
                    + "if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]); end; "
                    + "return n",
            Long.class);

    private final StringRedisTemplate redis;

    AnswerRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Counts one question and says whether it is within {@code limit}.
     *
     * @throws org.springframework.dao.DataAccessException when Redis cannot be reached; the caller fails closed
     */
    boolean allow(UUID identity, int limit) {
        Long count = redis.execute(INCREMENT_WITH_TTL,
                List.of("societix:ratelimit:copilot-answers:" + digest(identity.toString())),
                Long.toString(WINDOW.toMillis()));
        return count != null && count <= limit;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
