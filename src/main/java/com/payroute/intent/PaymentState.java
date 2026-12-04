package com.payroute.intent;

/**
 * Payment intent lifecycle states with monotonic progression ranks.
 */
public enum PaymentState {
    CREATED(10),
    ROUTED(20),
    AUTH_PENDING(30),
    UNKNOWN(35),
    AUTHORISED(40),
    CAPTURE_PENDING(50),
    FAILED(80),
    CAPTURED(100),
    CANCELLED(100),
    MANUAL_REVIEW(100);

    private final int rank;

    PaymentState(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }
}
