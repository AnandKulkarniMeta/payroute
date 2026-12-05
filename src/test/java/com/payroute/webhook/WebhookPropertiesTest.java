package com.payroute.webhook;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(WebhookPropertiesConfiguration.class);

    @Test
    void startupFailsWhenNoWebhookSecretIsConfigured() {
        contextRunner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("must contain at least one signing secret");
        });
    }

    @Test
    void startupFailsWhenAWebhookSecretIsShorterThanThirtyTwoCharacters() {
        contextRunner
                .withPropertyValues("payroute.psp.simpsp.webhook.secrets[0]=too-short")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("must be at least 32 characters");
                });
    }

    @Test
    void startupAcceptsAValidSecretAndUsesTheConfiguredTolerance() {
        contextRunner
                .withPropertyValues(
                        "payroute.psp.simpsp.webhook.secrets[0]=valid-test-webhook-secret-at-least-32-characters",
                        "payroute.psp.simpsp.webhook.tolerance=2s"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    WebhookProperties properties = context.getBean(WebhookProperties.class);
                    assertThat(properties.getSecrets()).containsExactly(
                            "valid-test-webhook-secret-at-least-32-characters"
                    );
                    assertThat(properties.getTolerance()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WebhookProperties.class)
    static class WebhookPropertiesConfiguration {
    }
}
