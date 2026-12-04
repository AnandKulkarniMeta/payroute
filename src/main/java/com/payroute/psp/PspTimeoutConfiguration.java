package com.payroute.psp;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({PspSimpspProperties.class, ConfirmDeadlineProperties.class})
public class PspTimeoutConfiguration {

    private static final Duration SAFETY_MARGIN = Duration.ofMillis(500);

    @Bean
    HttpClient simpspHttpClient(PspSimpspProperties psp, ConfirmDeadlineProperties confirm) {
        validateTimeoutBudget(psp, confirm);
        validateBaseUrl(psp.getBaseUrl());
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(psp.getConnectTimeout())
                .build();
    }

    static void validateTimeoutBudget(PspSimpspProperties psp, ConfirmDeadlineProperties confirm) {
        Duration connect = Objects.requireNonNull(psp.getConnectTimeout(), "psp.simpsp.connect-timeout");
        Duration read = Objects.requireNonNull(psp.getReadTimeout(), "psp.simpsp.read-timeout");
        Duration deadline = Objects.requireNonNull(confirm.getDeadline(), "payroute.confirm.deadline");
        if (connect.isNegative() || connect.isZero() || read.isNegative() || read.isZero()
                || deadline.isNegative() || deadline.isZero()
                || connect.plus(read).plus(SAFETY_MARGIN).compareTo(deadline) > 0) {
            throw new IllegalStateException(
                    "Invalid PSP timeout budget: psp.simpsp.connect-timeout=" + connect
                            + ", psp.simpsp.read-timeout=" + read
                            + ", payroute.confirm.deadline=" + deadline
                            + "; connect + read + 500ms must be <= deadline"
            );
        }
    }

    private static void validateBaseUrl(java.net.URI baseUrl) {
        if (baseUrl == null || baseUrl.getHost() == null
                || !("http".equalsIgnoreCase(baseUrl.getScheme()) || "https".equalsIgnoreCase(baseUrl.getScheme()))) {
            throw new IllegalStateException("psp.simpsp.base-url must be an absolute http(s) URL");
        }
    }
}
