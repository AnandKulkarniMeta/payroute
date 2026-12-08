package com.payroute.webhook;

import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentTransitionConstants;
import com.payroute.psp.CaptureResult;
import com.payroute.psp.PspResult;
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

    public Decision decideResolution(AttemptSnapshot attempt, PspResult result) {
        String type;
        String authorizationId;
        String declineCode = null;
        if (result instanceof PspResult.Approved approved) {
            type = "authorization.approved";
            authorizationId = approved.pspRef();
        } else if (result instanceof PspResult.Declined declined) {
            type = "authorization.declined";
            authorizationId = attempt.pspRef() == null ? "declined" : attempt.pspRef();
            declineCode = declined.code();
        } else {
            return Decision.forAttempt("CONFLICT", "Resolver result is not a final authorization outcome", attempt);
        }
        Decision decision = decide(
                resolutionEvent(attempt, type, authorizationId, null, declineCode),
                attempt
        );
        return withResolverCause(
                decision,
                result instanceof PspResult.Approved
                        ? PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER
                        : PaymentTransitionConstants.CAUSE_AUTH_DECLINED_BY_RESOLVER
        );
    }

    public Decision decideResolution(AttemptSnapshot attempt, CaptureResult result) {
        String type;
        String captureId = null;
        String declineCode = null;
        if (result instanceof CaptureResult.Captured captured) {
            type = "capture.captured";
            captureId = captured.pspCaptureRef();
        } else if (result instanceof CaptureResult.Declined declined) {
            type = "capture.declined";
            declineCode = declined.code();
        } else {
            return Decision.forAttempt("CONFLICT", "Resolver result is not a final capture outcome", attempt);
        }
        Decision decision = decide(
                resolutionEvent(attempt, type, attempt.successfulAuthorizationRef(), captureId, declineCode),
                attempt
        );
        return withResolverCause(
                decision,
                result instanceof CaptureResult.Captured
                        ? PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER
                        : PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER
        );
    }

    private WebhookEventPayload resolutionEvent(
            AttemptSnapshot attempt,
            String type,
            String authorizationId,
            String captureId,
            String declineCode
    ) {
        return new WebhookEventPayload(
                "resolver-" + attempt.attemptId(),
                type,
                java.time.Instant.EPOCH.toString(),
                new WebhookEventPayload.Data(
                        attempt.idempotencyKey(),
                        attempt.intentId().toString(),
                        authorizationId,
                        captureId,
                        attempt.amountMinor(),
                        attempt.currency(),
                        declineCode
                )
        );
    }

    private Decision withResolverCause(Decision decision, String cause) {
        if (!"APPLIED".equals(decision.outcome())) {
            return decision;
        }
        return new Decision(
                decision.outcome(),
                decision.details(),
                decision.intentId(),
                decision.attemptId(),
                decision.targetIntentState(),
                decision.targetAttemptState(),
                decision.pspRef(),
                decision.errorCode(),
                decision.attemptOutcome(),
                decision.failureCode(),
                cause
        );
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
            case "SUCCEEDED" ->
                    Decision.forAttempt("ALREADY_APPLIED", "Authorization was already approved", attempt);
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
            case "DECLINED" ->
                    Decision.forAttempt("ALREADY_APPLIED", "Authorization was already declined", attempt);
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
            case "SUCCEEDED", "CAPTURED" ->
                    Decision.forAttempt("ALREADY_APPLIED", "Capture was already completed", attempt);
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
            case "DECLINED" ->
                    Decision.forAttempt("ALREADY_APPLIED", "Capture was already declined", attempt);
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
            long version,
            String idempotencyKey
    ) {
        public AttemptSnapshot(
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
            this(requestPsp, psp, operation, attemptState, pspRef, currency, amountMinor,
                    intentId, intentState, successfulAuthorizationRef, attemptId, merchantId, version, "");
        }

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
