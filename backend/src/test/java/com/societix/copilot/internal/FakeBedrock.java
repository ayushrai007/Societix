package com.societix.copilot.internal;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * A local stand-in for Amazon Bedrock's Converse API ({@code POST /model/{modelId}/converse}), reached
 * through the adapter's endpoint override. No test ever calls AWS.
 */
final class FakeBedrock implements AutoCloseable {

    /** What the fake answers: a status, a body and headers, or a hang until released. */
    record Reply(int status, String body, Map<String, String> headers, boolean hang) {

        /** A Converse answer with a reasoning block (to be dropped) and a text block. */
        static Reply ok(String text, int tokensIn, int tokensOut) {
            return new Reply(200, """
                    {"output":{"message":{"role":"assistant","content":[
                      {"reasoningContent":{"reasoningText":{"text":"thinking that must be dropped","signature":"s"}}},
                      {"text":"%s"}]}},
                     "stopReason":"end_turn",
                     "usage":{"inputTokens":%d,"outputTokens":%d,"totalTokens":%d},
                     "metrics":{"latencyMs":12}}
                    """.formatted(text, tokensIn, tokensOut, tokensIn + tokensOut), Map.of(), false);
        }

        /** A Bedrock error, named the way the service names it in {@code x-amzn-ErrorType}. */
        static Reply error(int status, String errorType, String message) {
            return new Reply(status, "{\"message\":\"" + message + "\"}",
                    Map.of("x-amzn-ErrorType", errorType + ":http://internal.amazon.com/coral/com.amazon.bedrock/"),
                    false);
        }

        /** This reply with one more response header, such as a provider's {@code Retry-After}. */
        Reply withHeader(String name, String value) {
            Map<String, String> more = new HashMap<>(headers);
            more.put(name, value);
            return new Reply(status, body, Map.copyOf(more), hang);
        }

        static Reply hanging() {
            return new Reply(0, "", Map.of(), true);
        }
    }

    /** One request the fake received, with the {@link System#nanoTime()} it arrived at. */
    record Received(String model, String body, Map<String, List<String>> headers, long arrivedNanos) {}

    private final HttpServer server;
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile BiFunction<String, Integer, Reply> replies = (model, n) -> Reply.ok("ok", 1, 1);

    FakeBedrock() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * The test-only endpoint check: accepts exactly this fake's {@link #endpoint()} and hands every other value
     * to the application's {@link ModelTarget#checkEndpoint}, so a test can reach the fake but nothing else.
     */
    ModelTarget.EndpointCheck endpointCheck() {
        String fake = endpoint();
        return (where, value, region, allowNonIndiaInference) -> value.equals(fake) ? URI.create(fake)
                : ModelTarget.checkEndpoint(where, value, region, allowNonIndiaInference);
    }

    /** Sets the reply for (model id, 1-based call number of that model). */
    void replies(BiFunction<String, Integer, Reply> replies) {
        this.replies = replies;
    }

    int calls(String model) {
        AtomicInteger count = calls.get(model);
        return count == null ? 0 : count.get();
    }

    int totalCalls() {
        return calls.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    List<Received> received() {
        return received;
    }

    /** Lets every hanging request finish. */
    void release() {
        release.countDown();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String model = "unknown";
        if (path.startsWith("/model/") && path.endsWith("/converse")) {
            model = URLDecoder.decode(path.substring(7, path.length() - 9), StandardCharsets.UTF_8);
        }
        long arrived = System.nanoTime();
        int n = calls.computeIfAbsent(model, ignored -> new AtomicInteger()).incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        received.add(new Received(model, body, Map.copyOf(exchange.getRequestHeaders()), arrived));
        Reply reply = model.equals("unknown") ? Reply.error(404, "UnknownOperationException", "no such path")
                : replies.apply(model, n);
        if (reply.hang()) {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            reply = Reply.error(503, "ServiceUnavailableException", "released");
        }
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("x-amzn-RequestId", "fake-" + n);
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        try {
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } catch (IOException ignored) {
            // The client gave up (timeout or deadline); nothing to answer.
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        release();
        server.stop(0);
    }
}
