package com.payroute.intent;

import java.util.UUID;

@FunctionalInterface
public interface ConfirmFlowHooks {
    void afterAttemptRecorded(UUID intentId, UUID attemptId);

    default void beforeSettlement() {
    }
}
