package com.payroute.intent;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

@Configuration(proxyBeanMethods = false)
public class ResolverJitterConfiguration {

    @Bean
    DoubleSupplier resolverJitterSource() {
        return () -> ThreadLocalRandom.current().nextDouble();
    }
}
