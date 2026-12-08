package com.payroute.psp;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class PspCircuitBreakersTest {

    @Test
    void opensIndependentlyPerProviderAfterClassifiedFailures() {
        PspCircuitBreakerProperties properties = new PspCircuitBreakerProperties();
        properties.setWindowSize(2);
        properties.setMinimumCalls(2);
        properties.setFailureRateThreshold(50);
        PspCircuitBreakers breakers = new PspCircuitBreakers(
                properties,
                new SimpleMeterRegistry(),
                Clock.systemUTC()
        );

        breakers.authorize("simpsp", () -> new PspResult.Unknown("read_timeout"));
        breakers.authorize("simpsp", () -> new PspResult.RejectedBeforeSend("connection_refused"));

        assertThat(breakers.breaker("simpsp").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breakers.breaker("simpsp2").getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        AtomicBoolean called = new AtomicBoolean();
        PspCircuitBreakers.Call<PspResult> openResult = breakers.authorize(
                "simpsp",
                () -> {
                    called.set(true);
                    return new PspResult.Approved("must-not-run");
                }
        );
        assertThat(openResult.attempted()).isFalse();
        assertThat(openResult.result()).isEqualTo(new PspResult.RejectedBeforeSend("circuit_open"));
        assertThat(called).isFalse();
    }

    @Test
    void treatsDefinitivePspResultsAndNotFoundEnquiriesAsSuccesses() {
        PspCircuitBreakerProperties properties = new PspCircuitBreakerProperties();
        properties.setMinimumCalls(1);
        properties.setFailureRateThreshold(100);
        PspCircuitBreakers breakers = new PspCircuitBreakers(
                properties,
                new SimpleMeterRegistry(),
                Clock.systemUTC()
        );

        breakers.authorize("simpsp", () -> new PspResult.Declined("do_not_honour"));
        breakers.enquire("simpsp", PspEnquiryResult.NotFound::new);

        assertThat(breakers.breaker("simpsp").getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(2);
        assertThat(breakers.breaker("simpsp").getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void halfOpenBreakerAllowsOnlyConfiguredProbeCountAndClosesOnSuccess() {
        PspCircuitBreakerProperties properties = new PspCircuitBreakerProperties();
        properties.setMinimumCalls(2);
        properties.setHalfOpenProbes(2);
        PspCircuitBreakers breakers = new PspCircuitBreakers(
                properties,
                new SimpleMeterRegistry(),
                Clock.systemUTC()
        );
        CircuitBreaker breaker = breakers.breaker("simpsp");
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();

        assertThat(breakers.authorize("simpsp", () -> new PspResult.Approved("auth-1")).attempted())
                .isTrue();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(breakers.authorize("simpsp", () -> new PspResult.Approved("auth-2")).attempted())
                .isTrue();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breakers.authorize("simpsp", () -> new PspResult.Approved("auth-3")).attempted())
                .isTrue();
    }
}
