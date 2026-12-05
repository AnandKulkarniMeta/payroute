package com.payroute.intent;

import java.util.UUID;

@FunctionalInterface
public interface CaptureFlowHooks {
    void afterAttemptRecorded(UUID intentId, UUID attemptId);

    default void beforeSettlement() {
    }
}
