package com.payroute.webhook;

import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentStateMachine;
import com.payroute.intent.PaymentTransitionConstants;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookDecisionEnginePropertyTest {

    private static final UUID INTENT_ID = UUID.fromString("6d11af92-91d1-438a-98d7-f8757c483941");
    private static final UUID MERCHANT_ID = UUID.fromString("0114b52b-9ff4-46b4-9a40-e47ab652f9c4");
    private static final UUID AUTH_ATTEMPT_ID = UUID.fromString("326b8896-5338-4865-a873-99597176e278");
    private static final UUID CAPTURE_ATTEMPT_ID = UUID.fromString("f67f88c3-f0b0-4bdb-a242-59ac457a8741");

    private final WebhookDecisionEngine decisionEngine = new WebhookDecisionEngine();
    private final PaymentStateMachine stateMachine = new PaymentStateMachine();

    @Property(tries = 200)
    void randomValidEventSequencesNeverRegressOrPostCaptureTwice(
            @ForAll("eventSequences") List<String> generatedEvents,
            @ForAll boolean startsUnknown
    ) {
        Model model = new Model(startsUnknown);
        List<String> deliveries = new ArrayList<>();
        deliveries.add("authorization.approved");
        deliveries.add("authorization.approved");
        deliveries.addAll(generatedEvents);

        for (String eventType : deliveries) {
            if (eventType.startsWith("capture.") && !"SUCCEEDED".equals(model.authorizationAttemptState)) {
                continue;
            }
            if (eventType.startsWith("capture.")
                    && model.intentState == PaymentState.AUTHORISED
                    && "PENDING".equals(model.captureAttemptState)) {
                assertThat(stateMachine.isAllowed(PaymentState.AUTHORISED, PaymentState.CAPTURE_PENDING)).isTrue();
                model.intentState = PaymentState.CAPTURE_PENDING;
            }

            WebhookDecisionEngine.AttemptSnapshot attempt = model.attempt(eventType);
            WebhookDecisionEngine.Decision decision = decisionEngine.decide(event(eventType), attempt);
            if (!"APPLIED".equals(decision.outcome())) {
                continue;
            }

            PaymentState previousState = model.intentState;
            stateMachine.assertTransition(
                    previousState,
                    decision.targetIntentState(),
                    decision.transitionCause(),
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            );
            assertThat(stateMachine.isMonotonicProgression(
                    previousState,
                    decision.targetIntentState(),
                    decision.transitionCause(),
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            )).isTrue();
            if (previousState == PaymentState.CAPTURE_PENDING
                    && decision.targetIntentState() == PaymentState.AUTHORISED) {
                assertThat(decision.transitionCause())
                        .isEqualTo(PaymentTransitionConstants.CAUSE_CAPTURE_FAILED);
            } else {
                assertThat(decision.targetIntentState().rank()).isGreaterThan(previousState.rank());
            }

            model.intentState = decision.targetIntentState();
            if (eventType.startsWith("authorization.")) {
                model.authorizationAttemptState = decision.targetAttemptState();
                model.authorizationRef = decision.pspRef();
            } else {
                model.captureAttemptState = decision.targetAttemptState();
                model.captureRef = decision.pspRef();
                if ("capture.captured".equals(eventType)) {
                    model.capturePosts++;
                }
            }
            assertThat(model.capturePosts).isLessThanOrEqualTo(1);
        }
    }

    @Provide
    Arbitrary<List<String>> eventSequences() {
        return Arbitraries.of(
                        "authorization.pending",
                        "authorization.approved",
                        "authorization.declined",
                        "capture.pending",
                        "capture.captured",
                        "capture.declined"
                )
                .list()
                .ofMinSize(0)
                .ofMaxSize(80);
    }

    private WebhookEventPayload event(String type) {
        boolean capture = type.startsWith("capture.");
        return new WebhookEventPayload(
                "evt-" + type,
                type,
                "2026-01-01T00:00:00Z",
                new WebhookEventPayload.Data(
                        capture ? "capture-key" : "auth-key",
                        INTENT_ID.toString(),
                        "auth-1",
                        "capture.captured".equals(type) ? "capture-1" : null,
                        1500L,
                        "INR",
                        type.endsWith(".declined") ? "do_not_honour" : null
                )
        );
    }

    private static final class Model {
        private PaymentState intentState;
        private String authorizationAttemptState;
        private String authorizationRef;
        private String captureAttemptState = "PENDING";
        private String captureRef;
        private int capturePosts;

        private Model(boolean startsUnknown) {
            intentState = startsUnknown ? PaymentState.UNKNOWN : PaymentState.AUTH_PENDING;
            authorizationAttemptState = startsUnknown ? "UNKNOWN" : "PENDING";
        }

        private WebhookDecisionEngine.AttemptSnapshot attempt(String eventType) {
            boolean capture = eventType.startsWith("capture.");
            return new WebhookDecisionEngine.AttemptSnapshot(
                    "simpsp",
                    "simpsp",
                    capture ? "CAPTURE" : "AUTH",
                    capture ? captureAttemptState : authorizationAttemptState,
                    capture ? captureRef : authorizationRef,
                    "INR",
                    1500,
                    INTENT_ID,
                    intentState,
                    "SUCCEEDED".equals(authorizationAttemptState) ? authorizationRef : null,
                    capture ? CAPTURE_ATTEMPT_ID : AUTH_ATTEMPT_ID,
                    MERCHANT_ID,
                    1
            );
        }
    }
}
