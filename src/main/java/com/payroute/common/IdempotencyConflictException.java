package com.payroute.common;

import org.springframework.http.HttpStatus;

public class IdempotencyConflictException extends ApiProblemException {
    public IdempotencyConflictException(String message) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_reused_with_different_payload", message);
    }
}
