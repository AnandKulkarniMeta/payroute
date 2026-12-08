package com.payroute.psp;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({
        PspSimpspProperties.class,
        PspSimpsp2Properties.class,
        ConfirmDeadlineProperties.class
})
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

    @Bean
    HttpClient simpsp2HttpClient(PspSimpsp2Properties psp, ConfirmDeadlineProperties confirm) {
        validateBaseUrl(psp.getBaseUrl());
        validateTimeoutBudget(psp.getConnectTimeout(), psp.getReadTimeout(), confirm.getDeadline(), "psp.simpsp2");
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Objects.requireNonNull(psp.getConnectTimeout(), "psp.simpsp2.connect-timeout"))
                .build();
    }

    static void validateTimeoutBudget(PspSimpspProperties psp, ConfirmDeadlineProperties confirm) {
        validateTimeoutBudget(psp.getConnectTimeout(), psp.getReadTimeout(), confirm.getDeadline(), "psp.simpsp");
    }

    private static void validateTimeoutBudget(
            Duration connectTimeout,
            Duration readTimeout,
            Duration confirmDeadline,
            String prefix
    ) {
        Duration connect = Objects.requireNonNull(connectTimeout, prefix + ".connect-timeout");
        Duration read = Objects.requireNonNull(readTimeout, prefix + ".read-timeout");
        Duration deadline = Objects.requireNonNull(confirmDeadline, "payroute.confirm.deadline");
        if (connect.isNegative() || connect.isZero() || read.isNegative() || read.isZero()
                || deadline.isNegative() || deadline.isZero()
                || connect.plus(read).plus(SAFETY_MARGIN).compareTo(deadline) > 0) {
            throw new IllegalStateException(
                    "Invalid PSP timeout budget: " + prefix + ".connect-timeout=" + connect
                            + ", " + prefix + ".read-timeout=" + read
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
