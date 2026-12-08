package com.payroute.psp;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.net.http.HttpClient;

@Configuration(proxyBeanMethods = false)
public class PspAdapterConfiguration {

    @Bean
    @Primary
    SimPspAdapter simpspAdapter(
            @Qualifier("simpspHttpClient") HttpClient httpClient,
            PspSimpspProperties properties,
            PspOutcomeClassifier classifier
    ) {
        return new SimPspAdapter("simpsp", httpClient, properties, classifier);
    }

    @Bean
    SimPspAdapter simpsp2Adapter(
            @Qualifier("simpsp2HttpClient") HttpClient httpClient,
            PspSimpsp2Properties properties,
            PspOutcomeClassifier classifier
    ) {
        return new SimPspAdapter("simpsp2", httpClient, properties, classifier);
    }
}
