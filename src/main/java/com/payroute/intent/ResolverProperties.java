package com.payroute.intent;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConfigurationProperties(prefix = "payroute.resolver")
public class ResolverProperties {

    private boolean enabled = true;
    private Duration pollInterval = Duration.ofSeconds(30);
    private int batchSize = 50;
    private Duration minAge = Duration.ofSeconds(30);
    private Duration unresolvedWindow = Duration.ofMinutes(30);
    private Duration leaseDuration = Duration.ofMinutes(1);
    private Duration backoffBase = Duration.ofSeconds(2);
    private Duration backoffMax = Duration.ofMinutes(5);

    public void validate() {
        if (pollInterval == null || pollInterval.isNegative() || pollInterval.isZero()
                || batchSize < 1 || minAge == null || minAge.isNegative()
                || unresolvedWindow == null || unresolvedWindow.compareTo(minAge) <= 0
                || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()
                || backoffBase == null || backoffBase.isNegative() || backoffBase.isZero()
                || backoffMax == null || backoffMax.compareTo(backoffBase) < 0) {
            throw new IllegalStateException("Invalid payroute.resolver configuration");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = pollInterval;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public Duration getMinAge() {
        return minAge;
    }

    public void setMinAge(Duration minAge) {
        this.minAge = minAge;
    }

    public Duration getUnresolvedWindow() {
        return unresolvedWindow;
    }

    public void setUnresolvedWindow(Duration unresolvedWindow) {
        this.unresolvedWindow = unresolvedWindow;
    }

    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    public void setLeaseDuration(Duration leaseDuration) {
        this.leaseDuration = leaseDuration;
    }

    public Duration getBackoffBase() {
        return backoffBase;
    }

    public void setBackoffBase(Duration backoffBase) {
        this.backoffBase = backoffBase;
    }

    public Duration getBackoffMax() {
        return backoffMax;
    }

    public void setBackoffMax(Duration backoffMax) {
        this.backoffMax = backoffMax;
    }
}
