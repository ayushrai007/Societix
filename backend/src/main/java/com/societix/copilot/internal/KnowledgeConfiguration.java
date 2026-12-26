package com.societix.copilot.internal;

import com.societix.copilot.domain.HashingKnowledgeEmbedder;
import com.societix.copilot.domain.KnowledgeEmbedder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The embedder of the knowledge index: the local hashing embedder until a provider is chosen. */
@Configuration(proxyBeanMethods = false)
class KnowledgeConfiguration {

    @Bean
    KnowledgeEmbedder knowledgeEmbedder() {
        return new HashingKnowledgeEmbedder();
    }
}
