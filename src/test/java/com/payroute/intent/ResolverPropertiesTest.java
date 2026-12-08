package com.payroute.intent;

import com.payroute.psp.PspAdapterRegistry;
import com.payroute.psp.PspCircuitBreakers;
import com.payroute.webhook.WebhookDecisionApplier;
import com.payroute.webhook.WebhookDecisionEngine;
import com.payroute.webhook.WebhookProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ResolverPropertiesTest {

    @Test
    void validatesBackoffAndUnresolvedWindowBounds() {
        ResolverProperties properties = new ResolverProperties();
        properties.validate();

        properties.setBackoffMax(Duration.ofMillis(1));
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid payroute.resolver configuration");

        properties.setBackoffMax(Duration.ofMinutes(5));
        properties.setUnresolvedWindow(properties.getMinAge());
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid payroute.resolver configuration");
    }

    @Test
    void exponentialBackoffIsJitteredAndCapped() {
        ResolverProperties properties = new ResolverProperties();
        properties.setBackoffBase(Duration.ofMillis(100));
        properties.setBackoffMax(Duration.ofSeconds(1));

        assertThat(resolver(properties, 0).backoffFor(0)).isEqualTo(Duration.ofMillis(75));
        assertThat(resolver(properties, 1).backoffFor(0)).isEqualTo(Duration.ofMillis(125));
        assertThat(resolver(properties, 1).backoffFor(40)).isEqualTo(Duration.ofSeconds(1));
    }

    private PaymentResolver resolver(ResolverProperties properties, double jitter) {
        return new PaymentResolver(
                mock(JdbcTemplate.class),
                mock(PlatformTransactionManager.class),
                properties,
                Clock.systemUTC(),
                mock(PspAdapterRegistry.class),
                mock(PspCircuitBreakers.class),
                mock(WebhookProcessor.class),
                mock(WebhookDecisionEngine.class),
                mock(WebhookDecisionApplier.class),
                new PaymentStateMachine(),
                () -> jitter
        );
    }
}
