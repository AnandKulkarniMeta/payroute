package com.payroute.webhook;

import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentTransitionConstants;
import com.payroute.psp.CaptureResult;
import com.payroute.psp.PspResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookDecisionEngineTest {

    private static final UUID INTENT_ID = UUID.fromString("6d11af92-91d1-438a-98d7-f8757c483941");
    private static final UUID ATTEMPT_ID = UUID.fromString("326b8896-5338-4865-a873-99597176e278");
    private static final UUID MERCHANT_ID = UUID.fromString("0114b52b-9ff4-46b4-9a40-e47ab652f9c4");

    private final WebhookDecisionEngine decisionEngine = new WebhookDecisionEngine();

    @Test
    void decisionTableCoversEveryEventOperationAttemptAndIntentStateCombination() {
        List<String> eventTypes = List.of(
                "authorization.pending", "authorization.approved", "authorization.declined",
                "capture.pending", "capture.captured", "capture.declined"
        );
        List<String> operations = List.of("AUTH", "CAPTURE");
        List<String> attemptStates = List.of("PENDING", "UNKNOWN", "SUCCEEDED", "DECLINED", "REJECTED", "CAPTURED");

        for (String eventType : eventTypes) {
            for (String operation : operations) {
                for (String attemptState : attemptStates) {
                    for (PaymentState intentState : PaymentState.values()) {
                        WebhookDecisionEngine.Decision actual = decisionEngine.decide(
                                event(eventType),
                                attempt(operation, attemptState, intentState)
                        );
                        assertThat(actual.outcome())
                                .as("%s / %s / %s / %s", eventType, operation, attemptState, intentState)
                                .isEqualTo(expectedOutcome(eventType, operation, attemptState, intentState));
                    }
                }
            }
        }
    }

    @Test
    void missingAttemptAndCrossCheckFailuresAreClassifiedWithoutMutation() {
        assertThat(decisionEngine.decide(event("authorization.approved"), null).outcome())
                .isEqualTo("UNMATCHED");

        WebhookEventPayload wrongReference = event("authorization.approved", "another-intent");
        assertThat(decisionEngine.decide(
                wrongReference,
                attempt("AUTH", "UNKNOWN", PaymentState.UNKNOWN)
        ).outcome()).isEqualTo("MISMATCH");

        WebhookEventPayload wrongCaptureAuthorization = event("capture.captured");
        assertThat(decisionEngine.decide(
                wrongCaptureAuthorization,
                new WebhookDecisionEngine.AttemptSnapshot(
                        "simpsp", "simpsp", "CAPTURE", "UNKNOWN", null, "INR",
                        1500, INTENT_ID, PaymentState.UNKNOWN, "another-auth",
                        ATTEMPT_ID, MERCHANT_ID, 4
                )
        ).outcome()).isEqualTo("CONFLICT");
    }

    @Test
    void latePendingCaptureIsInformationalEvenAfterCaptureReferenceExists() {
        WebhookDecisionEngine.AttemptSnapshot captured = new WebhookDecisionEngine.AttemptSnapshot(
                "simpsp", "simpsp", "CAPTURE", "SUCCEEDED", "capture-1", "INR",
                1500, INTENT_ID, PaymentState.CAPTURED, "auth-1",
                ATTEMPT_ID, MERCHANT_ID, 4
        );

        assertThat(decisionEngine.decide(event("capture.pending"), captured).outcome())
                .isEqualTo("IGNORED_INFORMATIONAL");
    }

    @Test
    void successfulAuthorizationEventRemainsAlreadyAppliedAfterCapture() {
        WebhookDecisionEngine.AttemptSnapshot authorized = new WebhookDecisionEngine.AttemptSnapshot(
                "simpsp", "simpsp", "AUTH", "SUCCEEDED", "auth-1", "INR",
                1500, INTENT_ID, PaymentState.CAPTURED, null,
                ATTEMPT_ID, MERCHANT_ID, 4
        );

        assertThat(decisionEngine.decide(event("authorization.approved"), authorized).outcome())
                .isEqualTo("ALREADY_APPLIED");
    }

    @Test
    void resolverDecisionsUseResolverCausesForFinalAuthorizationAndCaptureResults() {
        WebhookDecisionEngine.AttemptSnapshot authorization = attempt(
                "AUTH", "UNKNOWN", PaymentState.UNKNOWN
        );
        authorization = new WebhookDecisionEngine.AttemptSnapshot(
                authorization.requestPsp(), authorization.psp(), authorization.operation(),
                authorization.attemptState(), authorization.pspRef(), authorization.currency(),
                authorization.amountMinor(), authorization.intentId(), authorization.intentState(),
                authorization.successfulAuthorizationRef(), authorization.attemptId(),
                authorization.merchantId(), authorization.version(), "auth-key"
        );
        assertThat(decisionEngine.decideResolution(
                authorization,
                new PspResult.Approved("auth-1")
        ).transitionCause()).isEqualTo(PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER);

        WebhookDecisionEngine.AttemptSnapshot capture = new WebhookDecisionEngine.AttemptSnapshot(
                "simpsp2", "simpsp2", "CAPTURE", "UNKNOWN", null, "INR",
                1500, INTENT_ID, PaymentState.UNKNOWN, "auth-1",
                ATTEMPT_ID, MERCHANT_ID, 4, "capture-key"
        );
        assertThat(decisionEngine.decideResolution(
                capture,
                new CaptureResult.Captured("capture-1")
        ).transitionCause()).isEqualTo(PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER);
    }

    private String expectedOutcome(
            String eventType,
            String operation,
            String attemptState,
            PaymentState intentState
    ) {
        boolean auth = eventType.startsWith("authorization.");
        if ((auth && !"AUTH".equals(operation)) || (!auth && !"CAPTURE".equals(operation))) {
            return "CONFLICT";
        }
        if (eventType.endsWith(".pending")) {
            return "IGNORED_INFORMATIONAL";
        }

        boolean positive = eventType.endsWith(".approved") || eventType.endsWith(".captured");
        boolean activeAttempt = "PENDING".equals(attemptState) || "UNKNOWN".equals(attemptState);
        boolean activeIntent = auth
                ? intentState == PaymentState.AUTH_PENDING || intentState == PaymentState.UNKNOWN
                : intentState == PaymentState.CAPTURE_PENDING || intentState == PaymentState.UNKNOWN;
        if (activeAttempt) {
            return activeIntent ? "APPLIED" : "CONFLICT";
        }

        boolean alreadyApplied = positive
                ? ("SUCCEEDED".equals(attemptState)
                    || (!auth && "CAPTURED".equals(attemptState)))
                : "DECLINED".equals(attemptState);
        return alreadyApplied ? "ALREADY_APPLIED" : "CONFLICT";
    }

    private WebhookEventPayload event(String type) {
        return event(type, INTENT_ID.toString());
    }

    private WebhookEventPayload event(String type, String reference) {
        return new WebhookEventPayload(
                "evt_test",
                type,
                "2026-01-01T00:00:00Z",
                new WebhookEventPayload.Data(
                        "payroute-key",
                        reference,
                        "auth-1",
                        "capture.captured".equals(type) ? "capture-1" : null,
                        1500L,
                        "INR",
                        type.endsWith(".declined") ? "do_not_honour" : null
                )
        );
    }

    private WebhookDecisionEngine.AttemptSnapshot attempt(
            String operation,
            String state,
            PaymentState intentState
    ) {
        return new WebhookDecisionEngine.AttemptSnapshot(
                "simpsp",
                "simpsp",
                operation,
                state,
                null,
                "INR",
                1500,
                INTENT_ID,
                intentState,
                "AUTH".equals(operation) ? null : "auth-1",
                ATTEMPT_ID,
                MERCHANT_ID,
                1
        );
    }
}
