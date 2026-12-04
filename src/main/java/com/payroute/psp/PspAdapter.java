package com.payroute.psp;

public interface PspAdapter {
    PspResult authorise(AuthRequest request, String idempotencyKey);
}
