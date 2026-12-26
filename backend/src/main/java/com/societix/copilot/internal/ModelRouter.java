package com.societix.copilot.internal;

import com.societix.copilot.domain.GenerationContextChunk;
import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationFailure.Reason;
import com.societix.copilot.domain.GenerationOutcome;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.GenerationResult;
import com.societix.copilot.domain.ModelContextKind;
import com.societix.copilot.domain.TextGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The {@link TextGenerator} behind the copilot. For each request it:
 *
 * <ol>
 *   <li>refuses, before any network call, context whose kind the data-residency guard does not allow;
 *   <li>runs the work on a virtual thread, at most {@code max-in-flight} at once, never on the caller's thread;
 *   <li>tries the use case's models in order, each under its own concurrency limit, retrying only timeouts,
 *       throttling and 5xx with capped exponential backoff, never sooner than the provider's Retry-After, and
 *       moving on to the next model when that pause cannot fit in the deadline;
 *   <li>stops at the use case's deadline, or the request's when that is shorter, cancelling the attempt in flight, so the caller always gets a
 *       result or a typed failure in time.
 * </ol>
 */
final class ModelRouter implements TextGenerator, AutoCloseable {

    /** Extra time the safety net gives the chain, which watches the deadline itself, before it cuts it off. */
    private static final Duration SAFETY_MARGIN = Duration.ofMillis(100);

    /** The least time a retry needs after its pause to be worth making; with less left, the model is skipped. */
    static final Duration MIN_ATTEMPT = Duration.ofMillis(100);

    private final Map<String, Plan> plans;
    private final Set<ModelContextKind> allowedContextKinds;
    private final Semaphore inFlight;
    private final ModelMetrics metrics;
    private final List<AutoCloseable> resources;
    private final ExecutorService executor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("copilot-model-", 0).factory());

    /** @param resources SDK and HTTP clients the router owns, closed in order by {@link #close()} */
    ModelRouter(Map<String, Plan> plans, Set<ModelContextKind> allowedContextKinds, int maxInFlight,
                ModelMetrics metrics, List<AutoCloseable> resources) {
        this.plans = Map.copyOf(plans);
        this.allowedContextKinds = Set.copyOf(allowedContextKinds);
        this.inFlight = new Semaphore(maxInFlight);
        this.metrics = metrics;
        this.resources = List.copyOf(resources);
    }

    /** A use case's deadline and its models in the order they are tried. */
    record Plan(Duration deadline, List<Route> routes) {
        Plan {
            routes = List.copyOf(routes);
        }
    }

    /** One model with its adapter and the concurrency permits shared by everything that calls it. */
    record Route(ModelTarget target, ModelClient client, Semaphore permits) {}

    @Override
    public CompletableFuture<GenerationOutcome> generate(GenerationRequest request) {
        Plan plan = plans.get(request.useCase());
        if (plan == null) {
            throw new IllegalArgumentException("No copilot model is configured for this use case");
        }
        long started = System.nanoTime();
        Duration budget = request.deadline() == null ? plan.deadline() : min(request.deadline(), plan.deadline());
        long deadline = started + budget.toNanos();
        for (GenerationContextChunk chunk : request.contextChunks()) {
            if (!allowedContextKinds.contains(chunk.kind())) {
                return finish(request, started, new GenerationFailure(Reason.REFUSED_BY_GUARD,
                        "Context of kind " + chunk.kind() + " may not be sent to a model "
                                + "(societix.copilot.models.allowed-context-kinds)"));
            }
        }
        if (!inFlight.tryAcquire()) {
            return finish(request, started,
                    new GenerationFailure(Reason.RATE_LIMITED, "Too many copilot generations in flight"));
        }
        CompletableFuture<GenerationOutcome> outcome = new CompletableFuture<>();
        Future<?> task;
        try {
            task = executor.submit(() -> {
                try {
                    outcome.complete(runChain(plan, request, started, deadline));
                } catch (RuntimeException | Error exception) {
                    outcome.complete(new GenerationFailure(Reason.UNAVAILABLE, "Copilot generation failed"));
                } finally {
                    inFlight.release();
                }
            });
        } catch (RejectedExecutionException exception) {
            inFlight.release();
            return finish(request, started,
                    new GenerationFailure(Reason.UNAVAILABLE, "Copilot generation is shutting down"));
        }
        GenerationFailure cutOff =
                new GenerationFailure(Reason.TIMEOUT, "No model answered before the use case deadline");
        outcome.completeOnTimeout(cutOff, budget.plus(SAFETY_MARGIN).toNanos(), TimeUnit.NANOSECONDS);
        return outcome.whenComplete((result, ignored) -> {
            if (result == cutOff) {
                task.cancel(true);
            }
            record(request.useCase(), started, result);
        });
    }

    private GenerationOutcome runChain(Plan plan, GenerationRequest request, long started, long deadline) {
        GenerationFailure last = new GenerationFailure(Reason.DISABLED, "No model is configured");
        for (Route route : plan.routes()) {
            if (remaining(deadline).isZero()) {
                break;
            }
            GenerationOutcome outcome = runRoute(route, request, started, deadline);
            if (outcome instanceof GenerationResult result) {
                return result;
            }
            GenerationFailure failure = (GenerationFailure) outcome;
            // A disabled fallback must not hide why the models before it failed.
            if (failure.reason() != Reason.DISABLED || last.reason() == Reason.DISABLED) {
                last = failure;
            }
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }
        if (remaining(deadline).isZero() || Thread.currentThread().isInterrupted()) {
            return new GenerationFailure(Reason.TIMEOUT, "No model answered before the use case deadline");
        }
        return last;
    }

    private GenerationOutcome runRoute(Route route, GenerationRequest request, long started, long deadline) {
        ModelTarget target = route.target();
        int maxOutputTokens = request.maxOutputTokens() == null ? target.maxOutputTokens()
                : Math.min(request.maxOutputTokens(), target.maxOutputTokens());
        for (int attempt = 0; ; attempt++) {
            if (!acquire(route, deadline)) {
                metrics.call(target, "busy", Duration.ZERO);
                return new GenerationFailure(Reason.RATE_LIMITED, "The model's concurrency limit is full");
            }
            Duration timeout = min(target.timeout(), remaining(deadline));
            if (timeout.isZero()) {
                route.permits().release();
                return new GenerationFailure(Reason.TIMEOUT, "No model answered before the use case deadline");
            }
            long callStarted = System.nanoTime();
            ModelClient.ModelCall call;
            try {
                call = route.client().call(target, request, maxOutputTokens, timeout);
            } finally {
                route.permits().release();
            }
            Duration callLatency = Duration.ofNanos(System.nanoTime() - callStarted);
            if (call instanceof ModelClient.ModelCall.Answered answered) {
                metrics.call(target, "success", callLatency);
                metrics.tokens(target, answered.tokensIn(), answered.tokensOut());
                return new GenerationResult(answered.text(), answered.tokensIn(), answered.tokensOut(),
                        Duration.ofNanos(System.nanoTime() - started), target.provider(), target.model());
            }
            ModelClient.ModelCall.Failed failed = (ModelClient.ModelCall.Failed) call;
            metrics.call(target, tag(failed.reason()), callLatency);
            GenerationFailure failure = new GenerationFailure(failed.reason(), failed.detail());
            if (!failed.retryable() || attempt >= target.retries()) {
                return failure;
            }
            Duration pause = backoff(target, attempt, failed.retryAfter());
            // A pause the deadline cannot hold (with room for one more attempt) means no retry on this model:
            // the chain moves on to the next one at once instead of sleeping into the deadline.
            if (pause.plus(MIN_ATTEMPT).compareTo(remaining(deadline)) > 0 || !sleep(pause)) {
                return failure;
            }
        }
    }

    private static boolean acquire(Route route, long deadline) {
        Duration wait = min(route.target().acquireWait(), remaining(deadline));
        try {
            return wait.isZero() ? route.permits().tryAcquire()
                    : route.permits().tryAcquire(wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The pause before retry {@code attempt + 1}: the local backoff, which doubles from {@code backoff} and is
     * capped at {@code backoff-max}, or the provider's Retry-After when that is longer. {@code backoff-max}
     * caps only the local backoff; the provider's delay is a minimum and is never shortened. Whether the
     * pause fits in the request deadline is the caller's check.
     */
    static Duration backoff(ModelTarget target, int attempt, Duration retryAfter) {
        Duration exponential = min(target.backoff().multipliedBy(1L << Math.min(attempt, 20)), target.backoffMax());
        return retryAfter != null && retryAfter.compareTo(exponential) > 0 ? retryAfter : exponential;
    }

    private static boolean sleep(Duration pause) {
        try {
            Thread.sleep(pause);
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private CompletableFuture<GenerationOutcome> finish(GenerationRequest request, long started,
                                                        GenerationFailure failure) {
        record(request.useCase(), started, failure);
        return CompletableFuture.completedFuture(failure);
    }

    private void record(String useCase, long started, GenerationOutcome outcome) {
        Duration latency = Duration.ofNanos(System.nanoTime() - started);
        if (outcome instanceof GenerationResult result) {
            metrics.generation(useCase, result.provider(), result.model(), "success", latency);
        } else if (outcome instanceof GenerationFailure failure) {
            metrics.generation(useCase, "none", "none", tag(failure.reason()), latency);
        }
    }

    private static String tag(Reason reason) {
        return reason.name().toLowerCase(Locale.ROOT);
    }

    private static Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        return nanos <= 0 ? Duration.ZERO : Duration.ofNanos(nanos);
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    @Override
    public void close() {
        executor.shutdownNow();
        for (AutoCloseable resource : resources) {
            try {
                resource.close();
            } catch (Exception ignored) {
                // Shutting down: nothing useful to do with a failed close.
            }
        }
    }
}
