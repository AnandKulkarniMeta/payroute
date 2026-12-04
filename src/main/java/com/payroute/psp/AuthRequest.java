package com.payroute.psp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payroute.common.RequestHasher;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public record AuthRequest(String reference, long amountMinor, String currency) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public AuthRequest {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(currency, "currency");
        if (reference.isBlank() || amountMinor <= 0 || !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Invalid authorization request");
        }
    }

    public byte[] canonicalBody() {
        try {
            String json = "{\"reference\":" + JSON.writeValueAsString(reference)
                    + ",\"amount_minor\":" + amountMinor
                    + ",\"currency\":" + JSON.writeValueAsString(currency) + "}";
            return json.getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not encode canonical PSP request body", ex);
        }
    }

    public String requestHash() {
        return RequestHasher.sha256Hex(canonicalBody());
    }
}
