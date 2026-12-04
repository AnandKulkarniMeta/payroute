package com.payroute.intent;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ConfirmFlowHooksConfiguration {

    @Bean
    @ConditionalOnMissingBean(ConfirmFlowHooks.class)
    ConfirmFlowHooks noOpConfirmFlowHooks() {
        return (intentId, attemptId) -> {
        };
    }
}
