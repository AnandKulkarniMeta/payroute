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
            Instant createdAt,
            Instant updatedAt,
            List<StateTransitionView> transitions
    ) {
        public static PaymentIntentView from(PaymentIntentEntity entity, List<StateTransitionEntity> transitions) {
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
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    transitions.stream().map(StateTransitionView::from).toList()
            );
        }
    }

    public record CreateIntentResult(int httpStatus, PaymentIntentView body) {
    }
}
