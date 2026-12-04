package com.payroute.psp;

public interface PspAdapter {
    String pspCode();

    PspResult authorise(AuthRequest request, String idempotencyKey);

    CaptureResult capture(CaptureRequest request);
}
