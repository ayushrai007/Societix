package com.societix.platform.error;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * The trace ID of the current request. {@code TraceIdFilter} sets it before any other filter, logs
 * carry it as {@code traceId}, and every problem response returns it, so support can find the
 * request in the logs.
 */
public final class TraceId {

    public static final String ATTRIBUTE = TraceId.class.getName();
    public static final String MDC_KEY = "traceId";
    public static final String RESPONSE_HEADER = "X-Trace-Id";
    private static final Pattern W3C = Pattern.compile("00-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}");

    private TraceId() {}

    /** Uses the W3C {@code traceparent} trace ID when the caller sent a valid one, else a new one. */
    static String from(String traceparent) {
        if (traceparent != null) {
            var match = W3C.matcher(traceparent.trim());
            if (match.matches() && !match.group(1).equals("0".repeat(32))) {
                return match.group(1);
            }
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static String of(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute(ATTRIBUTE);
        if (value instanceof String traceId) {
            return traceId;
        }
        String fromLogs = MDC.get(MDC_KEY);
        return fromLogs != null ? fromLogs : UUID.randomUUID().toString().replace("-", "");
    }
}
