package com.payroute.intent;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class IntentModels {

    private IntentModels() {
    }

    public record CreateIntentCommand(
            long amountMinor,
            String currency,
            String paymentMethod,
            String bankCode
    ) {
    }

    public record StateTransitionView(
            UUID id,
            PaymentState fromState,
            PaymentState toState,
            String cause,
            String actor,
            Instant at
    ) {
        public static StateTransitionView from(StateTransitionEntity entity) {
            return new StateTransitionView(
                    entity.getId(),
                    entity.getFromState(),
                    entity.getToState(),
                    entity.getCause(),
                    entity.getActor(),
                    entity.getAt()
            );
        }
    }

    public record PaymentAttemptView(
            String psp,
            String operation,
            int attemptNo,
            String state,
            String errorCode,
            Instant startedAt,
            Instant finishedAt
    ) {
        public static PaymentAttemptView from(PaymentAttemptEntity entity) {
            return new PaymentAttemptView(
                    entity.getPsp(),
                    entity.getOperation(),
                    entity.getAttemptNo(),
                    entity.getState(),
                    entity.getErrorCode(),
                    entity.getStartedAt(),
                    entity.getFinishedAt()
            );
        }
    }

    public record PaymentIntentView(
            UUID id,
            UUID merchantId,
            long amountMinor,
            String currency,
            String paymentMethod,
            String bankCode,
            PaymentState state,
            long version,
            UUID capturedAttemptId,
            long refundedAmountMinor,
            String failureCode,
            Instant createdAt,
            Instant updatedAt,
            List<StateTransitionView> transitions,
            List<PaymentAttemptView> attempts
    ) {
        public static PaymentIntentView from(PaymentIntentEntity entity,
                                             List<StateTransitionEntity> transitions,
                                             List<PaymentAttemptEntity> attempts) {
            return new PaymentIntentView(
                    entity.getId(),
                    entity.getMerchantId(),
                    entity.getAmountMinor(),
                    entity.getCurrency(),
                    entity.getPaymentMethod(),
                    entity.getBankCode(),
                    entity.getState(),
                    entity.getVersion(),
                    entity.getCapturedAttemptId(),
                    entity.getRefundedAmountMinor(),
                    entity.getFailureCode(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    transitions.stream().map(StateTransitionView::from).toList(),
                    attempts.stream().map(PaymentAttemptView::from).toList()
            );
        }
    }

    public record CreateIntentResult(int httpStatus, PaymentIntentView body) {
    }

    public record ConfirmIntentResult(int httpStatus, PaymentIntentView body) {
    }
}
