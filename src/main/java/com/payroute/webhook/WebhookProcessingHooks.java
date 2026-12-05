package com.payroute.webhook;

import java.util.UUID;

@FunctionalInterface
public interface WebhookProcessingHooks {

    void afterEventInserted(WebhookEventPayload event);

    default void afterLedgerPosted(UUID intentId) {
    }
}
