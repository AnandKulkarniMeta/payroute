package com.payroute.webhook;

import org.springframework.stereotype.Component;

@Component
public class NoopWebhookProcessingHooks implements WebhookProcessingHooks {

    @Override
    public void afterEventInserted(WebhookEventPayload event) {
    }
}
