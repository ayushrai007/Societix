package com.societix.copilot.internal;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

/** Builds the copilot's {@link com.societix.copilot.domain.TextGenerator} from {@link ModelProperties}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ModelProperties.class)
class ModelConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ModelConfiguration.class);

    @Bean(destroyMethod = "close")
    ModelRouter copilotTextGenerator(ModelProperties properties, Environment environment, MeterRegistry meters,
                                     ObjectProvider<JsonMapper> jsonMapper) {
        return router(properties, environment::getProperty, meters,
                jsonMapper.getIfAvailable(() -> JsonMapper.builder().build()));
    }

    /**
     * @param secrets reads an environment variable by name; only API keys are read this way, and their
     *     values are never logged
     */
    static ModelRouter router(ModelProperties properties, UnaryOperator<String> secrets, MeterRegistry meters,
                              JsonMapper json) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        Map<String, List<ModelTarget>> chains = new HashMap<>();
        Map<String, Integer> limits = new HashMap<>();
        properties.useCases().forEach((useCase, settings) -> {
            List<ModelTarget> chain = settings.chain().stream()
                    .map(target -> ModelTarget.resolve(useCase, target))
                    .toList();
            chain.forEach(target -> limits.merge(target.permitKey(), target.concurrency(), Math::min));
            chains.put(useCase, chain);
        });
        // One semaphore per provider and model, shared by every use case that calls it, sized by the
        // smallest limit configured for that pair.
        Map<String, Semaphore> permits = new HashMap<>();
        limits.forEach((key, limit) -> permits.put(key, new Semaphore(limit)));

        Map<String, ModelRouter.Plan> plans = new HashMap<>();
        chains.forEach((useCase, chain) -> {
            List<ModelRouter.Route> routes = new ArrayList<>();
            for (ModelTarget target : chain) {
                routes.add(new ModelRouter.Route(target, client(target, secrets, http, json),
                        permits.get(target.permitKey())));
            }
            plans.put(useCase, new ModelRouter.Plan(properties.useCases().get(useCase).deadline(), routes));
        });
        return new ModelRouter(plans, properties.allowedContextKinds(), properties.maxInFlight(),
                new ModelMetrics(meters));
    }

    private static ModelClient client(ModelTarget target, UnaryOperator<String> secrets, HttpClient http,
                                      JsonMapper json) {
        if (target.provider().equals(ModelTarget.NONE)) {
            log.info("Copilot use case {} has provider none: it abstains", target.useCase());
            return new DisabledModelClient("Provider none is configured for this use case");
        }
        String key = secrets.apply(target.apiKeyVariable());
        if (key == null || key.isBlank()) {
            log.warn("Copilot use case {} model {}/{}: {} is not set, so this model abstains",
                    target.useCase(), target.provider(), target.model(), target.apiKeyVariable());
            return new DisabledModelClient("No API key is configured for this model");
        }
        log.info("Copilot use case {} uses {}/{}", target.useCase(), target.provider(), target.model());
        return new GeminiModelClient(http, json, key.trim());
    }
}
