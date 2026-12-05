package com.payroute.webhook;

import com.fasterxml.jackson.annotation.JsonProperty;

public record WebhookEventPayload(
        @JsonProperty("event_id") String eventId,
        String type,
        @JsonProperty("created_at") String createdAt,
        Data data
) {
    public record Data(
            @JsonProperty("idempotency_key") String idempotencyKey,
            String reference,
            @JsonProperty("authorization_id") String authorizationId,
            @JsonProperty("capture_id") String captureId,
            @JsonProperty("amount_minor") Long amountMinor,
            String currency,
            @JsonProperty("decline_code") String declineCode
    ) {
    }
}
