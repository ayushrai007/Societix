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
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;

/**
 * The shipped application.yml: Amazon Bedrock in India, Claude Haiku 5.5 by default (pending the product
 * owner's choice) with GPT-5.6 Luna as the fallback, both guards on, and no credentials needed to start.
 */
class ModelDefaultsTest {

    @Test
    void theShippedDefaultsBindToBedrockInIndiaWithHaikuThenLunaAndTheGuardsOn() throws Exception {
        ModelProperties properties = shipped();

        assertThat(properties.allowedContextKinds()).containsExactly(ModelContextKind.HELP);
        assertThat(properties.allowNonIndiaInference()).isFalse();
        assertThat(properties.requireCredentials()).isFalse();
        assertThat(properties.useCases()).containsOnlyKeys("answers", "drafts");
        for (String useCase : List.of("answers", "drafts")) {
            List<ModelTarget> chain = properties.useCases().get(useCase).chain().stream()
                    .map(target -> ModelTarget.resolve(useCase, target, false))
                    .toList();
            ModelTarget primary = chain.getFirst();
            assertThat(primary.provider()).isEqualTo("bedrock");
            assertThat(primary.model()).isEqualTo("in.anthropic.claude-haiku-5-5");
            assertThat(primary.region()).isEqualTo("ap-south-1");
            // No override is shipped, so the Regional endpoint of the India region is pinned.
            assertThat(primary.endpoint()).hasToString("https://bedrock-runtime.ap-south-1.amazonaws.com");
            assertThat(primary.temperature()).isNull();
            assertThat(chain).hasSize(2);
            ModelTarget fallback = chain.get(1);
            assertThat(fallback.provider()).isEqualTo("bedrock");
            assertThat(fallback.model()).isEqualTo("in.openai.gpt-5.6-luna");
            // The fallback takes the region, timeout and output cap of the model above unless set.
            assertThat(fallback.region()).isEqualTo(primary.region());
            assertThat(fallback.timeout()).isEqualTo(primary.timeout());
            assertThat(fallback.maxOutputTokens()).isEqualTo(primary.maxOutputTokens());
            assertThat(fallback.endpoint()).isEqualTo(primary.endpoint());
            assertThat(fallback.retries()).isZero();
        }
        assertThat(properties.useCases().get("answers").deadline()).isEqualTo(Duration.ofSeconds(8));
        assertThat(properties.useCases().get("drafts").chain().getFirst().maxOutputTokens()).isEqualTo(2048);
    }

    @Test
    void withoutCredentialsTheApplicationStillBuildsAndEveryUseCaseAbstains() throws Exception {
        AwsCredentialsProvider none = () -> {
            throw SdkClientException.create("no credentials in this test");
        };
        try (ModelRouter router = ModelConfiguration.router(shipped(), none, new SimpleMeterRegistry())) {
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
