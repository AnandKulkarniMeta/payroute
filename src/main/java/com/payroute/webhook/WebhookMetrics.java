package com.payroute.webhook;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class WebhookMetrics {

    private final MeterRegistry meterRegistry;

    public WebhookMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void processed(String outcome) {
        meterRegistry.counter("webhook_events_total", "outcome", outcome).increment();
    }

    public void rejected(String reason) {
        meterRegistry.counter("webhook_rejected_total", "reason", reason).increment();
    }
}
