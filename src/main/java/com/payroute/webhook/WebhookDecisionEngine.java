package com.payroute.webhook;

import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentTransitionConstants;
import org.springframework.stereotype.Component;

import java.util.Set;

@Component
public class WebhookDecisionEngine {

    private static final Set<String> AUTHORIZATION_EVENTS = Set.of(
            "authorization.pending", "authorization.approved", "authorization.declined"
    );
    private static final Set<String> CAPTURE_EVENTS = Set.of(
            "capture.pending", "capture.captured", "capture.declined"
    );

    public Decision decide(WebhookEventPayload event, AttemptSnapshot attempt) {
        if (attempt == null) {
            return Decision.withoutMutation("UNMATCHED", "No attempt matched the idempotency key");
        }

        WebhookEventPayload.Data data = event.data();
        if (!attempt.intentId().toString().equals(data.reference())
                || !attempt.amountMinorEquals(data.amountMinor())
                || !attempt.currency().equals(data.currency())) {
            return Decision.forAttempt("MISMATCH", "Webhook reference or payment details did not match", attempt);
        }

        boolean authEvent = AUTHORIZATION_EVENTS.contains(event.type());
        boolean captureEvent = CAPTURE_EVENTS.contains(event.type());
        if ((!authEvent && !captureEvent)
                || (authEvent && !"AUTH".equals(attempt.operation()))
                || (captureEvent && !"CAPTURE".equals(attempt.operation()))) {
            return Decision.forAttempt("CONFLICT", "Event type does not match the attempt operation", attempt);
        }
        if (!attempt.psp().equals(attempt.requestPsp())) {
            return Decision.forAttempt("CONFLICT", "Attempt PSP does not match the webhook PSP", attempt);
        }

        if (captureEvent && (attempt.successfulAuthorizationRef() == null
                || !attempt.successfulAuthorizationRef().equals(data.authorizationId()))) {
            return Decision.forAttempt("CONFLICT", "Capture authorization did not match the successful authorization", attempt);
        }

        if (event.type().endsWith(".pending")) {
            return Decision.forAttempt("IGNORED_INFORMATIONAL", "Pending events do not change payment state", attempt);
        }

        if (attempt.pspRef() != null) {
            String eventReference = authEvent ? data.authorizationId() : data.captureId();
            if (!attempt.pspRef().equals(eventReference)) {
                return Decision.forAttempt("CONFLICT", "PSP reference did not match the existing attempt reference", attempt);
            }
        }
        return switch (event.type()) {
            case "authorization.approved" -> authorizePositive(event, attempt);
            case "authorization.declined" -> authorizationNegative(event, attempt);
            case "capture.captured" -> capturePositive(event, attempt);
            case "capture.declined" -> captureNegative(event, attempt);
            default -> Decision.forAttempt("CONFLICT", "Unsupported webhook event type", attempt);
        };
    }

    private Decision authorizePositive(WebhookEventPayload event, AttemptSnapshot attempt) {
        return switch (attempt.attemptState()) {
            case "PENDING", "UNKNOWN" -> {
                if (attempt.intentState() != PaymentState.AUTH_PENDING
                        && attempt.intentState() != PaymentState.UNKNOWN) {
                    yield Decision.forAttempt("CONFLICT", "Authorization attempt and intent states disagree", attempt);
                }
                yield Decision.apply(
                        attempt,
                        PaymentState.AUTHORISED,
                        "SUCCEEDED",
                        event.data().authorizationId(),
                        null,
                        "approved",
                        null,
                        attempt.intentState() == PaymentState.UNKNOWN
                                ? PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED
                                : PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_APPROVED
                );
            }
            case "SUCCEEDED" -> attempt.intentState() == PaymentState.AUTHORISED
                    ? Decision.forAttempt("ALREADY_APPLIED", "Authorization was already approved", attempt)
                    : Decision.forAttempt("CONFLICT", "Successful authorization has an unexpected intent state", attempt);
            case "DECLINED", "REJECTED" ->
                    Decision.forAttempt("CONFLICT", "Positive event contradicts the attempt state", attempt);
            default -> Decision.forAttempt("CONFLICT", "Positive event contradicts the attempt state", attempt);
        };
    }

    private Decision authorizationNegative(WebhookEventPayload event, AttemptSnapshot attempt) {
        return switch (attempt.attemptState()) {
            case "PENDING", "UNKNOWN" -> {
                if (attempt.intentState() != PaymentState.AUTH_PENDING
                        && attempt.intentState() != PaymentState.UNKNOWN) {
                    yield Decision.forAttempt("CONFLICT", "Authorization attempt and intent states disagree", attempt);
                }
                yield Decision.apply(
                        attempt,
                        PaymentState.FAILED,
                        "DECLINED",
                        null,
                        event.data().declineCode(),
                        "declined",
                        event.data().declineCode(),
                        attempt.intentState() == PaymentState.UNKNOWN
                                ? PaymentTransitionConstants.CAUSE_WEBHOOK_AUTH_DECLINED
                                : PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_DECLINED
                );
            }
            case "DECLINED" -> attempt.intentState() == PaymentState.FAILED
                    ? Decision.forAttempt("ALREADY_APPLIED", "Authorization was already declined", attempt)
                    : Decision.forAttempt("CONFLICT", "Declined authorization has an unexpected intent state", attempt);
            default -> Decision.forAttempt("CONFLICT", "Negative event contradicts the attempt state", attempt);
        };
    }

    private Decision capturePositive(WebhookEventPayload event, AttemptSnapshot attempt) {
        return switch (attempt.attemptState()) {
            case "PENDING", "UNKNOWN" -> {
                if (attempt.intentState() != PaymentState.CAPTURE_PENDING
                        && attempt.intentState() != PaymentState.UNKNOWN) {
                    yield Decision.forAttempt("CONFLICT", "Capture attempt and intent states disagree", attempt);
                }
                yield Decision.apply(
                        attempt,
                        PaymentState.CAPTURED,
                        "SUCCEEDED",
                        event.data().captureId(),
                        null,
                        "captured",
                        null,
                        attempt.intentState() == PaymentState.UNKNOWN
                                ? PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_CONFIRMED
                                : PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_SUCCEEDED
                );
            }
            case "SUCCEEDED", "CAPTURED" -> attempt.intentState() == PaymentState.CAPTURED
                    ? Decision.forAttempt("ALREADY_APPLIED", "Capture was already completed", attempt)
                    : Decision.forAttempt("CONFLICT", "Successful capture has an unexpected intent state", attempt);
            case "DECLINED", "REJECTED" ->
                    Decision.forAttempt("CONFLICT", "Positive event contradicts the attempt state", attempt);
            default -> Decision.forAttempt("CONFLICT", "Positive event contradicts the attempt state", attempt);
        };
    }

    private Decision captureNegative(WebhookEventPayload event, AttemptSnapshot attempt) {
        return switch (attempt.attemptState()) {
            case "PENDING", "UNKNOWN" -> {
                if (attempt.intentState() != PaymentState.CAPTURE_PENDING
                        && attempt.intentState() != PaymentState.UNKNOWN) {
                    yield Decision.forAttempt("CONFLICT", "Capture attempt and intent states disagree", attempt);
                }
                yield Decision.apply(
                        attempt,
                        PaymentState.AUTHORISED,
                        "DECLINED",
                        null,
                        event.data().declineCode(),
                        "declined",
                        null,
                        PaymentTransitionConstants.CAUSE_CAPTURE_FAILED
                );
            }
            case "DECLINED" -> attempt.intentState() == PaymentState.AUTHORISED
                    ? Decision.forAttempt("ALREADY_APPLIED", "Capture was already declined", attempt)
                    : Decision.forAttempt("CONFLICT", "Declined capture has an unexpected intent state", attempt);
            default -> Decision.forAttempt("CONFLICT", "Negative event contradicts the attempt state", attempt);
        };
    }

    public record AttemptSnapshot(
            String requestPsp,
            String psp,
            String operation,
            String attemptState,
            String pspRef,
            String currency,
            long amountMinor,
            java.util.UUID intentId,
            PaymentState intentState,
            String successfulAuthorizationRef,
            java.util.UUID attemptId,
            java.util.UUID merchantId,
            long version
    ) {
        boolean amountMinorEquals(Long value) {
            return value != null && amountMinor == value;
        }
    }

    public record Decision(
            String outcome,
            String details,
            java.util.UUID intentId,
            java.util.UUID attemptId,
            PaymentState targetIntentState,
            String targetAttemptState,
            String pspRef,
            String errorCode,
            String attemptOutcome,
            String failureCode,
            String transitionCause
    ) {
        static Decision withoutMutation(String outcome, String details) {
            return new Decision(outcome, details, null, null, null, null, null, null, null, null, null);
        }

        static Decision forAttempt(String outcome, String details, AttemptSnapshot attempt) {
            return new Decision(
                    outcome, details, attempt.intentId(), attempt.attemptId(),
                    null, null, null, null, null, null, null
            );
        }

        static Decision apply(
                AttemptSnapshot attempt,
                PaymentState targetIntentState,
                String targetAttemptState,
                String pspRef,
                String errorCode,
                String attemptOutcome,
                String failureCode,
                String transitionCause
        ) {
            return new Decision(
                    "APPLIED", null, attempt.intentId(), attempt.attemptId(),
                    targetIntentState, targetAttemptState, pspRef, errorCode,
                    attemptOutcome, failureCode, transitionCause
            );
        }
    }
}
