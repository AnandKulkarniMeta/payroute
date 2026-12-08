package com.payroute.intent;

import com.payroute.common.IllegalStateTransitionException;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentStateMachineTest {

    private final PaymentStateMachine stateMachine = new PaymentStateMachine();

    private static final Map<PaymentState, Set<PaymentState>> EXPECTED_LEGAL = new EnumMap<>(PaymentState.class);

    static {
        EXPECTED_LEGAL.put(PaymentState.CREATED, EnumSet.of(
                PaymentState.ROUTED, PaymentState.FAILED, PaymentState.CANCELLED));
        EXPECTED_LEGAL.put(PaymentState.ROUTED, EnumSet.of(PaymentState.AUTH_PENDING, PaymentState.CANCELLED));
        EXPECTED_LEGAL.put(PaymentState.AUTH_PENDING, EnumSet.of(
                PaymentState.AUTHORISED, PaymentState.CAPTURED, PaymentState.FAILED, PaymentState.UNKNOWN));
        EXPECTED_LEGAL.put(PaymentState.AUTHORISED, EnumSet.of(PaymentState.CAPTURE_PENDING, PaymentState.CANCELLED));
        EXPECTED_LEGAL.put(PaymentState.CAPTURE_PENDING, EnumSet.of(
                PaymentState.CAPTURED, PaymentState.FAILED, PaymentState.UNKNOWN));
        EXPECTED_LEGAL.put(PaymentState.UNKNOWN, EnumSet.of(
                PaymentState.AUTHORISED, PaymentState.CAPTURED, PaymentState.FAILED, PaymentState.MANUAL_REVIEW));
        EXPECTED_LEGAL.put(PaymentState.FAILED, EnumSet.of(PaymentState.ROUTED));
        EXPECTED_LEGAL.put(PaymentState.MANUAL_REVIEW, EnumSet.of(
                PaymentState.AUTHORISED, PaymentState.CAPTURED, PaymentState.FAILED));
        EXPECTED_LEGAL.put(PaymentState.CAPTURED, EnumSet.noneOf(PaymentState.class));
        EXPECTED_LEGAL.put(PaymentState.CANCELLED, EnumSet.noneOf(PaymentState.class));
    }

    @Test
    void everyLegalAndIllegalPairIsEnforcedByCentralTable() {
        for (PaymentState from : PaymentState.values()) {
            Set<PaymentState> expectedTargets = EXPECTED_LEGAL.get(from);
            for (PaymentState to : PaymentState.values()) {
                if (expectedTargets.contains(to)) {
                    assertThat(stateMachine.isAllowed(from, to))
                            .as("Expected transition %s -> %s to be legal", from, to)
                            .isTrue();
                    assertThatCode(() -> {
                        if (from == PaymentState.CREATED && to == PaymentState.FAILED) {
                            stateMachine.assertTransition(from, to, "no_route");
                        } else {
                            stateMachine.assertTransition(from, to);
                        }
                    })
                            .doesNotThrowAnyException();
                } else {
                    assertThat(stateMachine.isAllowed(from, to))
                            .as("Expected transition %s -> %s to be illegal", from, to)
                            .isFalse();
                    assertThatThrownBy(() -> stateMachine.assertTransition(from, to))
                            .isInstanceOf(IllegalStateTransitionException.class)
                            .hasMessageContaining(from.name())
                            .hasMessageContaining(to.name());
                }
            }
        }
    }

    @Test
    void nullStatesAreRejected() {
        assertThat(stateMachine.isAllowed(null, PaymentState.CREATED)).isFalse();
        assertThat(stateMachine.isAllowed(PaymentState.CREATED, null)).isFalse();
        assertThatThrownBy(() -> stateMachine.assertTransition(null, PaymentState.CREATED))
                .isInstanceOf(IllegalStateTransitionException.class);
    }

    @Test
    void createdCanFailOnlyWhenThereIsNoRoute() {
        assertThatThrownBy(() -> stateMachine.assertTransition(PaymentState.CREATED, PaymentState.FAILED))
                .isInstanceOf(IllegalStateTransitionException.class)
                .hasMessageContaining("no_route");
        assertThatCode(() -> stateMachine.assertTransition(PaymentState.CREATED, PaymentState.FAILED, "no_route"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> stateMachine.assertTransition(PaymentState.CREATED, PaymentState.FAILED, "declined"))
                .isInstanceOf(IllegalStateTransitionException.class)
                .hasMessageContaining("no_route");
    }

    @Test
    void captureRollbackRequiresAnApprovedCauseAndCaptureFlowActor() {
        for (String cause : Set.of("capture_failed", "capture_not_sent")) {
            assertThatCode(() -> stateMachine.assertTransition(
                    PaymentState.CAPTURE_PENDING,
                    PaymentState.AUTHORISED,
                    cause,
                    "capture-flow"
            )).doesNotThrowAnyException();
        }

        assertThatThrownBy(() -> stateMachine.assertTransition(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                "capture_failed",
                "confirm-flow"
        )).isInstanceOf(IllegalStateTransitionException.class);
        assertThatThrownBy(() -> stateMachine.assertTransition(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                "capture_unknown",
                "capture-flow"
        )).isInstanceOf(IllegalStateTransitionException.class);
        assertThatThrownBy(() -> stateMachine.assertTransition(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                "capture_failed"
        )).isInstanceOf(IllegalStateTransitionException.class);

        assertThat(stateMachine.isAllowed(PaymentState.CAPTURE_PENDING, PaymentState.AUTHORISED)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED
        )).isFalse();
        assertThat(stateMachine.isMonotonicProgression(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                PaymentTransitionConstants.CAUSE_CAPTURE_FAILED,
                PaymentTransitionConstants.ACTOR_CAPTURE_FLOW
        )).isTrue();
        assertThat(stateMachine.isMonotonicProgression(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                PaymentTransitionConstants.CAUSE_CAPTURE_FAILED,
                PaymentTransitionConstants.ACTOR_WEBHOOK
        )).isTrue();
        assertThat(stateMachine.isMonotonicProgression(
                PaymentState.CAPTURE_PENDING,
                PaymentState.AUTHORISED,
                PaymentTransitionConstants.CAUSE_CAPTURE_NOT_SENT,
                PaymentTransitionConstants.ACTOR_WEBHOOK
        )).isFalse();
    }

    @Test
    void webhookTransitionsRequireTheirSpecificActorAndCause() {
        List<Transition> webhookTransitions = List.of(
                new Transition(PaymentState.AUTH_PENDING, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_APPROVED),
                new Transition(PaymentState.AUTH_PENDING, PaymentState.FAILED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_DECLINED),
                new Transition(PaymentState.UNKNOWN, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED),
                new Transition(PaymentState.UNKNOWN, PaymentState.FAILED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_AUTH_DECLINED),
                new Transition(PaymentState.CAPTURE_PENDING, PaymentState.CAPTURED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_SUCCEEDED),
                new Transition(PaymentState.UNKNOWN, PaymentState.CAPTURED,
                        PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_CONFIRMED),
                new Transition(PaymentState.CAPTURE_PENDING, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_FAILED),
                new Transition(PaymentState.UNKNOWN, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_FAILED)
        );

        for (Transition transition : webhookTransitions) {
            assertThatCode(() -> stateMachine.assertTransition(
                    transition.from(),
                    transition.to(),
                    transition.cause(),
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            )).doesNotThrowAnyException();
            assertThatThrownBy(() -> stateMachine.assertTransition(
                    transition.from(),
                    transition.to(),
                    transition.cause(),
                    PaymentTransitionConstants.ACTOR_CONFIRM_FLOW
            )).isInstanceOf(IllegalStateTransitionException.class);
            assertThatThrownBy(() -> stateMachine.assertTransition(
                    transition.from(),
                    transition.to(),
                    "wrong_cause",
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            )).isInstanceOf(IllegalStateTransitionException.class);
        }

        assertThat(stateMachine.isAllowed(PaymentState.CAPTURE_PENDING, PaymentState.AUTHORISED)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(
                PaymentState.UNKNOWN,
                PaymentState.AUTHORISED,
                PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED,
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW
        )).isFalse();
    }

    @Test
    void resolverTransitionsRequireResolverActorAndMatchingCause() {
        List<Transition> resolverTransitions = List.of(
                new Transition(PaymentState.AUTH_PENDING, PaymentState.UNKNOWN,
                        PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED),
                new Transition(PaymentState.UNKNOWN, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER),
                new Transition(PaymentState.UNKNOWN, PaymentState.FAILED,
                        PaymentTransitionConstants.CAUSE_AUTH_DECLINED_BY_RESOLVER),
                new Transition(PaymentState.CAPTURE_PENDING, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER),
                new Transition(PaymentState.UNKNOWN, PaymentState.AUTHORISED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER),
                new Transition(PaymentState.CAPTURE_PENDING, PaymentState.CAPTURED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER),
                new Transition(PaymentState.UNKNOWN, PaymentState.CAPTURED,
                        PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER),
                new Transition(PaymentState.UNKNOWN, PaymentState.MANUAL_REVIEW,
                        PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT)
        );

        for (Transition transition : resolverTransitions) {
            assertThatCode(() -> stateMachine.assertTransition(
                    transition.from(),
                    transition.to(),
                    transition.cause(),
                    PaymentTransitionConstants.ACTOR_RESOLVER
            )).doesNotThrowAnyException();
            assertThatThrownBy(() -> stateMachine.assertTransition(
                    transition.from(),
                    transition.to(),
                    transition.cause(),
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            )).isInstanceOf(IllegalStateTransitionException.class);
        }
    }

    @Test
    void monotonicRankRuleBlocksRegressionsAndNonMonotonicEvents() {
        // Valid forward async/webhook progressions
        assertThat(stateMachine.isMonotonicProgression(PaymentState.CREATED, PaymentState.ROUTED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.AUTH_PENDING, PaymentState.AUTHORISED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.AUTH_PENDING, PaymentState.CAPTURED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.CAPTURE_PENDING, PaymentState.CAPTURED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.UNKNOWN, PaymentState.AUTHORISED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.UNKNOWN, PaymentState.CAPTURED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.UNKNOWN, PaymentState.FAILED)).isTrue();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.UNKNOWN, PaymentState.MANUAL_REVIEW)).isTrue();

        // Regressions or non-monotonic paths must be blocked
        assertThat(stateMachine.isMonotonicProgression(PaymentState.CAPTURED, PaymentState.AUTHORISED)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.CAPTURED, PaymentState.AUTH_PENDING)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.AUTHORISED, PaymentState.AUTH_PENDING)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.FAILED, PaymentState.ROUTED)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.MANUAL_REVIEW, PaymentState.CAPTURED)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.AUTH_PENDING, PaymentState.UNKNOWN)).isFalse();
        assertThat(stateMachine.isMonotonicProgression(PaymentState.CAPTURE_PENDING, PaymentState.UNKNOWN)).isFalse();
    }

    private record Transition(PaymentState from, PaymentState to, String cause) {
    }
}
