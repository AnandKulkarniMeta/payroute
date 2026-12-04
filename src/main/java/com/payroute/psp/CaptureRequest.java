package com.payroute.psp;

import com.payroute.common.RequestHasher;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public record CaptureRequest(String authorizationId, long amountMinor, String idempotencyKey) {

    public CaptureRequest {
        Objects.requireNonNull(authorizationId, "authorizationId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        if (authorizationId.isBlank() || amountMinor <= 0 || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Invalid capture request");
        }
    }

    public byte[] canonicalBody() {
        return ("{\"amount_minor\":" + amountMinor + "}").getBytes(StandardCharsets.UTF_8);
    }

    public String requestHash() {
        return RequestHasher.sha256Hex(canonicalBody());
    }
}
