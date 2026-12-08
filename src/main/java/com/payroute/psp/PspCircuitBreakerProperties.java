package com.payroute.psp;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConfigurationProperties(prefix = "payroute.psp.circuit-breaker")
public class PspCircuitBreakerProperties {

    private int windowSize = 10;
    private int minimumCalls = 5;
    private float failureRateThreshold = 50;
    private Duration openWait = Duration.ofSeconds(10);
    private int halfOpenProbes = 2;

    @PostConstruct
    public void validate() {
        if (windowSize < 2 || minimumCalls < 1 || minimumCalls > windowSize
                || failureRateThreshold <= 0 || failureRateThreshold > 100
                || openWait == null || openWait.isNegative() || openWait.isZero()
                || halfOpenProbes < 1) {
            throw new IllegalStateException("Invalid payroute.psp.circuit-breaker configuration");
        }
    }

    public int getWindowSize() {
        return windowSize;
    }

    public void setWindowSize(int windowSize) {
        this.windowSize = windowSize;
    }

    public int getMinimumCalls() {
        return minimumCalls;
    }

    public void setMinimumCalls(int minimumCalls) {
        this.minimumCalls = minimumCalls;
    }

    public float getFailureRateThreshold() {
        return failureRateThreshold;
    }

    public void setFailureRateThreshold(float failureRateThreshold) {
        this.failureRateThreshold = failureRateThreshold;
    }

    public Duration getOpenWait() {
        return openWait;
    }

    public void setOpenWait(Duration openWait) {
        this.openWait = openWait;
    }

    public int getHalfOpenProbes() {
        return halfOpenProbes;
    }

    public void setHalfOpenProbes(int halfOpenProbes) {
        this.halfOpenProbes = halfOpenProbes;
    }
}
