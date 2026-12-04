package com.payroute.intent;

import com.payroute.common.IllegalStateTransitionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Single centralized transition table and monotonic progression validator for payment intents.
 * All state changes must pass through this class; ad-hoc state updates are prohibited.
 */
@Component
public class PaymentStateMachine {

    private static final Logger log = LoggerFactory.getLogger(PaymentStateMachine.class);
    private static final String CAPTURE_FLOW_ACTOR = "capture-flow";
    private static final Set<String> CAPTURE_ROLLBACK_CAUSES = Set.of("capture_failed", "capture_not_sent");

    private static final Map<PaymentState, Set<PaymentState>> TRANSITIONS;

    static {
        EnumMap<PaymentState, Set<PaymentState>> map = new EnumMap<>(PaymentState.class);
        map.put(PaymentState.CREATED, EnumSet.of(
                PaymentState.ROUTED,
                PaymentState.FAILED,
                PaymentState.CANCELLED
        ));
        map.put(PaymentState.ROUTED, EnumSet.of(
                PaymentState.AUTH_PENDING,
                PaymentState.CANCELLED
        ));
        map.put(PaymentState.AUTH_PENDING, EnumSet.of(
                PaymentState.AUTHORISED,
                PaymentState.CAPTURED,
                PaymentState.FAILED,
                PaymentState.UNKNOWN
        ));
        map.put(PaymentState.AUTHORISED, EnumSet.of(
                PaymentState.CAPTURE_PENDING,
                PaymentState.CANCELLED
        ));
        map.put(PaymentState.CAPTURE_PENDING, EnumSet.of(
                PaymentState.CAPTURED,
                PaymentState.FAILED,
                PaymentState.UNKNOWN
        ));
        map.put(PaymentState.UNKNOWN, EnumSet.of(
                PaymentState.AUTHORISED,
                PaymentState.CAPTURED,
                PaymentState.FAILED,
                PaymentState.MANUAL_REVIEW
        ));
        // Explicit re-routing on retryable AUTH failure only; never reachable via monotonic webhooks.
        map.put(PaymentState.FAILED, EnumSet.of(
                PaymentState.ROUTED
        ));
        // Manual OPS resolution only; never automatic or monotonic.
        map.put(PaymentState.MANUAL_REVIEW, EnumSet.of(
                PaymentState.AUTHORISED,
                PaymentState.CAPTURED,
                PaymentState.FAILED
        ));
        map.put(PaymentState.CAPTURED, EnumSet.noneOf(PaymentState.class));
        map.put(PaymentState.CANCELLED, EnumSet.noneOf(PaymentState.class));
        TRANSITIONS = Collections.unmodifiableMap(map);
    }

    public boolean isAllowed(PaymentState from, PaymentState to) {
        if (from == null || to == null) {
            return false;
        }
        return TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    /**
     * Validates a direct state machine transition and rejects/logs illegal transitions.
     */
    public void assertTransition(PaymentState from, PaymentState to) {
        if (from == PaymentState.CREATED && to == PaymentState.FAILED) {
            log.warn("Rejected CREATED -> FAILED transition without no_route cause");
            throw new IllegalStateTransitionException("CREATED may transition to FAILED only for no_route");
        }
        if (!isAllowed(from, to)) {
            log.warn("Rejected illegal payment state transition from={} to={}", from, to);
            throw new IllegalStateTransitionException(
                    "Illegal state transition from " + from + " to " + to
            );
        }
    }

    public void assertTransition(PaymentState from, PaymentState to, String cause) {
        if (from == PaymentState.CREATED && to == PaymentState.FAILED) {
            if (!isAllowed(from, to)) {
                assertTransition(from, to);
            }
            if ("no_route".equals(cause)) {
                return;
            }
            throw new IllegalStateTransitionException("CREATED may transition to FAILED only for no_route");
        }
        assertTransition(from, to);
    }

    public void assertTransition(PaymentState from, PaymentState to, String cause, String actor) {
        if (from == PaymentState.CAPTURE_PENDING && to == PaymentState.AUTHORISED) {
            if (CAPTURE_FLOW_ACTOR.equals(actor) && CAPTURE_ROLLBACK_CAUSES.contains(cause)) {
                return;
            }
            log.warn("Rejected CAPTURE_PENDING -> AUTHORISED transition cause={} actor={}", cause, actor);
            throw new IllegalStateTransitionException(
                    "CAPTURE_PENDING may return to AUTHORISED only for a capture failure or unsent request"
            );
        }
        assertTransition(from, to, cause);
    }

    /**
     * Enforces monotonic progression for asynchronous/webhook updates so stale or
     * out-of-order events can never move state backwards or bypass MANUAL_REVIEW/FAILED locks.
     */
    public boolean isMonotonicProgression(PaymentState current, PaymentState incoming) {
        if (!isAllowed(current, incoming)) {
            return false;
        }
        if (current == PaymentState.FAILED || current == PaymentState.MANUAL_REVIEW) {
            return false;
        }
        if (incoming == PaymentState.UNKNOWN) {
            return false;
        }
        return incoming.rank() > current.rank();
    }

    public Map<PaymentState, Set<PaymentState>> transitionTable() {
        return TRANSITIONS;
    }
}
