package com.societix.copilot.internal;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.SdkEventLoopGroup;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClientBuilder;

/** Builds the copilot's {@link com.societix.copilot.domain.TextGenerator} from {@link ModelProperties}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ModelProperties.class)
class ModelConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ModelConfiguration.class);

    @Bean(destroyMethod = "close")
    ModelRouter copilotTextGenerator(ModelProperties properties, MeterRegistry meters) {
        return router(properties, DefaultCredentialsProvider.builder().build(), meters);
    }

    /**
     * @param credentials the AWS credentials provider; the default chain in the application, a fixed or
     *     empty one in tests. The router closes it.
     */
    static ModelRouter router(ModelProperties properties, AwsCredentialsProvider credentials, MeterRegistry meters) {
        return router(properties, credentials, meters, ModelTarget::checkEndpoint);
    }

    /**
     * {@link #router(ModelProperties, AwsCredentialsProvider, MeterRegistry)} with another endpoint check. Only
     * tests call this, to reach a local fake Bedrock; the application has no setting that does the same.
     */
    static ModelRouter router(ModelProperties properties, AwsCredentialsProvider credentials, MeterRegistry meters,
                              ModelTarget.EndpointCheck endpoints) {
        AwsCredentials awsCredentials = new AwsCredentials(credentials);
        Map<String, List<ModelTarget>> chains = new HashMap<>();
        Map<String, Integer> limits = new HashMap<>();
        properties.useCases().forEach((useCase, settings) -> {
            List<ModelTarget> chain = settings.chain().stream()
                    .map(target -> ModelTarget.resolve(useCase, target, properties.allowNonIndiaInference(),
                            endpoints))
                    .toList();
            chain.forEach(target -> limits.merge(target.permitKey(), target.concurrency(), Math::min));
            chains.put(useCase, chain);
        });
        boolean anyBedrock = chains.values().stream().flatMap(List::stream)
                .anyMatch(target -> target.provider().equals(ModelTarget.BEDROCK));
        if (anyBedrock && properties.requireCredentials()) {
            awsCredentials.require();
        }
        // One semaphore per provider, region and model, shared by every use case that calls it, sized by the
        // smallest limit configured for it.
        Map<String, Semaphore> permits = new HashMap<>();
        limits.forEach((key, limit) -> permits.put(key, new Semaphore(limit)));

        // One SDK client per region and endpoint, all on one Netty HTTP client. The router owns the event loop
        // group, so closing it does not wait out Netty's default two-second quiet period.
        SdkEventLoopGroup eventLoops = anyBedrock ? SdkEventLoopGroup.builder().build() : null;
        SdkAsyncHttpClient http = anyBedrock ? NettyNioAsyncHttpClient.builder()
                .eventLoopGroup(eventLoops)
                .connectionTimeout(properties.connectTimeout())
                .tlsNegotiationTimeout(properties.connectTimeout())
                .connectionAcquisitionTimeout(properties.connectTimeout())
                .maxConcurrency(properties.maxInFlight())
                .tcpKeepAlive(true)
                .build() : null;
        Map<String, BedrockRuntimeAsyncClient> sdkClients = new LinkedHashMap<>();
        Map<String, ModelRouter.Plan> plans = new HashMap<>();
        chains.forEach((useCase, chain) -> {
            List<ModelRouter.Route> routes = new ArrayList<>();
            for (ModelTarget target : chain) {
                ModelClient client;
                if (target.provider().equals(ModelTarget.NONE)) {
                    log.info("Copilot use case {} has provider none: it abstains", useCase);
                    client = new DisabledModelClient("Provider none is configured for this use case");
                } else {
                    BedrockRuntimeAsyncClient sdk = sdkClients.computeIfAbsent(
                            target.region() + " " + target.endpoint(), ignored -> bedrock(target,
                                    properties.allowNonIndiaInference(), credentials, http, List.of()));
                    client = new BedrockModelClient(sdk, awsCredentials);
                    if (ModelTarget.outsideIndia(target.model(), target.region()) != null) {
                        log.warn("Copilot use case {} uses bedrock/{} in {}, which may process requests outside "
                                + "India (allow-non-india-inference is true)", useCase, target.model(),
                                target.region());
                    } else {
                        log.info("Copilot use case {} uses bedrock/{} in {}", useCase, target.model(),
                                target.region());
                    }
                }
                routes.add(new ModelRouter.Route(target, client, permits.get(target.permitKey())));
            }
            plans.put(useCase, new ModelRouter.Plan(properties.useCases().get(useCase).deadline(), routes));
        });
        List<AutoCloseable> resources = new ArrayList<>(sdkClients.values());
        if (http != null) {
            resources.add(http);
            resources.add(() -> eventLoops.eventLoopGroup().shutdownGracefully(0, 1, TimeUnit.SECONDS));
        }
        resources.add(awsCredentials);
        return new ModelRouter(plans, properties.allowedContextKinds(), properties.maxInFlight(),
                new ModelMetrics(meters), resources);
    }

    /**
     * One SDK client for a target. While {@code allowNonIndiaInference} is {@code false}, the client always gets
     * an explicit {@code endpointOverride}: the target's validated endpoint, which {@link ModelTarget#checkEndpoint}
     * pins to the Regional Bedrock Runtime endpoint of the India region when no override is configured. An
     * explicit override comes first in the SDK's endpoint resolution, so {@code AWS_ENDPOINT_URL},
     * {@code AWS_ENDPOINT_URL_BEDROCK_RUNTIME}, the {@code aws.endpointUrl} and
     * {@code aws.endpointUrlBedrockRuntime} system properties and {@code endpoint_url} (and
     * {@code bedrock_runtime.endpoint_url}, and a {@code [services]} section) in a shared config profile are
     * never read. The region is set here, so a profile's or the environment's region does not apply, and FIPS
     * and dual-stack are switched off, so {@code use_fips_endpoint} or {@code use_dualstack_endpoint} from the
     * environment or a profile cannot fail the client (Bedrock Runtime has neither endpoint in India).
     *
     * <p>While {@code allowNonIndiaInference} is {@code true}, a target with no override is left to the SDK's
     * own endpoint resolution, including those settings.
     *
     * @param interceptors extra execution interceptors; none in the application, a capturing one in tests
     */
    static BedrockRuntimeAsyncClient bedrock(ModelTarget target, boolean allowNonIndiaInference,
                                             AwsCredentialsProvider credentials, SdkAsyncHttpClient http,
                                             List<ExecutionInterceptor> interceptors) {
        BedrockRuntimeAsyncClientBuilder builder = BedrockRuntimeAsyncClient.builder()
                .region(Region.of(target.region()))
                .credentialsProvider(credentials)
                .httpClient(http)
                // The router owns retries, backoff and fallbacks; the SDK makes exactly one attempt.
                .overrideConfiguration(override -> {
                    override.retryStrategy(AwsRetryStrategy.doNotRetry());
                    interceptors.forEach(override::addExecutionInterceptor);
                });
        if (!allowNonIndiaInference) {
            if (target.endpoint() == null) {
                throw new IllegalStateException("societix.copilot.models.use-cases." + target.useCase()
                        + ": no validated Bedrock Runtime endpoint in India to pin");
            }
            builder.endpointOverride(target.endpoint()).fipsEnabled(false).dualstackEnabled(false);
        } else if (target.endpoint() != null) {
            builder.endpointOverride(target.endpoint());
        }
        return builder.build();
    }
}
