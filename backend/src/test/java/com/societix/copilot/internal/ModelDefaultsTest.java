package com.societix.copilot.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.copilot.domain.GenerationFailure;
import com.societix.copilot.domain.GenerationRequest;
import com.societix.copilot.domain.ModelContextKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

/** The shipped application.yml: Gemini 3.5 Flash-Lite by default, the guard on, and no key needed to start. */
class ModelDefaultsTest {

    @Test
    void theShippedDefaultsBindToGeminiFlashLiteWithTheGuardOn() throws Exception {
        ModelProperties properties = shipped();

        assertThat(properties.allowedContextKinds()).containsExactly(ModelContextKind.HELP);
        assertThat(properties.useCases()).containsOnlyKeys("answers", "drafts");
        for (String useCase : List.of("answers", "drafts")) {
            List<ModelTarget> chain = properties.useCases().get(useCase).chain().stream()
                    .map(target -> ModelTarget.resolve(useCase, target))
                    .toList();
            ModelTarget primary = chain.getFirst();
            assertThat(primary.provider()).isEqualTo("gemini");
            assertThat(primary.model()).isEqualTo("gemini-3.5-flash-lite");
            assertThat(primary.generateUri()).hasToString(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent");
            assertThat(primary.apiKeyVariable()).isEqualTo("SOCIETIX_COPILOT_GEMINI_API_KEY");
            // The fallback inherits the endpoint and key and changes only what it sets.
            assertThat(chain).hasSize(2);
            assertThat(chain.get(1).model()).isEqualTo("gemini-3.5-flash");
            assertThat(chain.get(1).generateUri().getHost()).isEqualTo("generativelanguage.googleapis.com");
            assertThat(chain.get(1).retries()).isZero();
        }
        assertThat(properties.useCases().get("answers").deadline()).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void withoutAKeyTheApplicationStillBuildsAndEveryUseCaseAbstains() throws Exception {
        try (ModelRouter router = ModelConfiguration.router(shipped(), name -> null, new SimpleMeterRegistry(),
                JsonMapper.builder().build())) {
            for (String useCase : List.of("answers", "drafts")) {
                var outcome = router.generate(new GenerationRequest(useCase, "", List.of(), "How do I pay?", null))
                        .get(2, TimeUnit.SECONDS);
                assertThat(outcome).isInstanceOfSatisfying(GenerationFailure.class,
                        failure -> assertThat(failure.reason()).isEqualTo(GenerationFailure.Reason.DISABLED));
            }
        }
    }

    private static ModelProperties shipped() throws Exception {
        MutablePropertySources sources = new MutablePropertySources();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources))
                .bind("societix.copilot.models", Bindable.of(ModelProperties.class))
                .orElseThrow(() -> new IllegalStateException("not bound"));
    }
}
