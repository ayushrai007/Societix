package com.societix.copilot.internal;

import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Copilot conversations (SOC-181 part 3): settings and the executor turns are answered on. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConversationProperties.class)
class ConversationConfiguration {

    @Bean(destroyMethod = "")
    CopilotTurnExecutor copilotTurnExecutor() {
        var threads = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("copilot-turn-", 0).factory());
        return threads::execute;
    }
}
