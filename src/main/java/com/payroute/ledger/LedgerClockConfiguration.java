package com.payroute.ledger;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
class LedgerClockConfiguration {

    @Bean
    @ConditionalOnMissingBean(Clock.class)
    Clock payRouteClock() {
        return Clock.systemUTC();
    }
}
