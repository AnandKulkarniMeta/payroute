package com.payroute.psp;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

@Component
public class PspCircuitBreakers {

    private final CircuitBreakerRegistry registry;
    private final Map<String, java.time.Instant> stateChangedAt = new ConcurrentHashMap<>();
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    public PspCircuitBreakers(
            PspCircuitBreakerProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.getWindowSize())
                .minimumNumberOfCalls(properties.getMinimumCalls())
                .failureRateThreshold(properties.getFailureRateThreshold())
                .waitDurationInOpenState(properties.getOpenWait())
                .permittedNumberOfCallsInHalfOpenState(properties.getHalfOpenProbes())
                .build();
        registry = CircuitBreakerRegistry.of(config);
        for (String psp : new String[]{"simpsp", "simpsp2"}) {
            CircuitBreaker breaker = registry.circuitBreaker(psp);
            stateChangedAt.put(psp, clock.instant());
            breaker.getEventPublisher().onStateTransition(event ->
                    stateChangedAt.put(psp, clock.instant()));
        }
    }

    public Call<PspResult> authorize(String psp, Supplier<PspResult> call) {
        return execute(psp, call, result ->
                        result instanceof PspResult.Approved || result instanceof PspResult.Declined,
                () -> new PspResult.RejectedBeforeSend("circuit_open"));
    }

    public Call<CaptureResult> capture(String psp, Supplier<CaptureResult> call) {
        return execute(psp, call, result ->
                        result instanceof CaptureResult.Captured || result instanceof CaptureResult.Declined,
                () -> new CaptureResult.RejectedBeforeSend("circuit_open"));
    }

    public Call<PspEnquiryResult> enquire(String psp, Supplier<PspEnquiryResult> call) {
        return execute(psp, call, result ->
                        !(result instanceof PspEnquiryResult.Unavailable),
                () -> new PspEnquiryResult.Unavailable("circuit_open"));
    }

    private <T> Call<T> execute(
            String psp,
            Supplier<T> call,
            Predicate<T> success,
            Supplier<T> circuitOpenValue
    ) {
        CircuitBreaker breaker = registry.circuitBreaker(psp);
        if (!breaker.tryAcquirePermission()) {
            return new Call<>(circuitOpenValue.get(), false);
        }
        long start = System.nanoTime();
        try {
            T result = call.get();
            long durationNanos = System.nanoTime() - start;
            if (success.test(result)) {
                breaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
            } else {
                breaker.onError(durationNanos, TimeUnit.NANOSECONDS,
                        new IllegalStateException("PSP call classified as failure"));
            }
            return new Call<>(result, true);
        } catch (RuntimeException exception) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, exception);
            throw exception;
        }
    }

    public CircuitBreaker breaker(String psp) {
        return registry.circuitBreaker(psp);
    }

    public java.util.List<Health> health() {
        return registry.getAllCircuitBreakers().stream()
                .map(breaker -> new Health(
                        breaker.getName(),
                        breaker.getState().name(),
                        breaker.getMetrics().getFailureRate(),
                        breaker.getMetrics().getNumberOfSuccessfulCalls(),
                        breaker.getMetrics().getNumberOfFailedCalls(),
                        stateChangedAt.getOrDefault(breaker.getName(), clock.instant())
                ))
                .sorted(java.util.Comparator.comparing(Health::psp))
                .toList();
    }

    public void recordFailover() {
        meterRegistry.counter("payroute.psp.failover.count").increment();
    }

    public void recordResolverOutcome(String outcome) {
        meterRegistry.counter("payroute.resolver.outcomes", "outcome", outcome).increment();
    }

    public double failoverCount() {
        return meterRegistry.counter("payroute.psp.failover.count").count();
    }

    public Map<String, Double> resolverOutcomes() {
        return meterRegistry.getMeters().stream()
                .filter(meter -> meter.getId().getName().equals("payroute.resolver.outcomes"))
                .collect(java.util.stream.Collectors.toUnmodifiableMap(
                        meter -> meter.getId().getTag("outcome"),
                        meter -> meterRegistry.get(meter.getId().getName())
                                .tag("outcome", meter.getId().getTag("outcome"))
                                .counter().count()
                ));
    }

    public record Call<T>(T result, boolean attempted) {
    }

    public record Health(
            String psp,
            String state,
            float failureRate,
            int successfulCalls,
            int failedCalls,
            java.time.Instant lastStateChange
    ) {
    }
}
