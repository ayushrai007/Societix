package com.societix.platform.notification.internal;

import com.societix.platform.notification.ResidentContactResolver;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Supplies a safe fallback only if no tenant-scoped contact resolver is registered. */
@Configuration(proxyBeanMethods = false)
class ResidentContactConfiguration {

    @Bean
    @ConditionalOnMissingBean(ResidentContactResolver.class)
    ResidentContactResolver unconfiguredResidentContactResolver() {
        return new UnconfiguredResidentContactResolver();
    }
}
