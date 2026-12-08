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
    private static final Set<String> CAPTURE_ROLLBACK_CAUSES = Set.of(
            PaymentTransitionConstants.CAUSE_CAPTURE_FAILED,
            PaymentTransitionConstants.CAUSE_CAPTURE_NOT_SENT
    );
    private static final Set<String> WEBHOOK_CAUSES = Set.of(
            PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_APPROVED,
            PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED,
            PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_DECLINED,
            PaymentTransitionConstants.CAUSE_WEBHOOK_AUTH_DECLINED,
            PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_SUCCEEDED,
            PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_CONFIRMED
    );
    private static final Set<String> RESOLVER_CAUSES = Set.of(
            PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER,
            PaymentTransitionConstants.CAUSE_AUTH_DECLINED_BY_RESOLVER,
            PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER,
            PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER,
            PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED,
            PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT
    );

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
            if (PaymentTransitionConstants.CAUSE_NO_ROUTE.equals(cause)) {
                return;
            }
            throw new IllegalStateTransitionException("CREATED may transition to FAILED only for no_route");
        }
        assertTransition(from, to);
    }

    public void assertTransition(PaymentState from, PaymentState to, String cause, String actor) {
        if (from == PaymentState.CAPTURE_PENDING && to == PaymentState.AUTHORISED) {
            if (isMonotonicProgression(from, to, cause, actor)) {
                return;
            }
            log.warn("Rejected CAPTURE_PENDING -> AUTHORISED transition cause={} actor={}", cause, actor);
            throw new IllegalStateTransitionException(
                    "CAPTURE_PENDING may return to AUTHORISED only for a capture failure or unsent request"
            );
        }

        if (from == PaymentState.UNKNOWN && to == PaymentState.AUTHORISED) {
            if (isMonotonicProgression(from, to, cause, actor)) {
                return;
            }
            rejectContextualTransition(from, to, cause, actor);
        }
        if (from == PaymentState.UNKNOWN && to == PaymentState.FAILED) {
            if (isMonotonicProgression(from, to, cause, actor)) {
                return;
            }
            rejectContextualTransition(from, to, cause, actor);
        }
        if (from == PaymentState.UNKNOWN && to == PaymentState.CAPTURED) {
            if (isMonotonicProgression(from, to, cause, actor)) {
                return;
            }
            rejectContextualTransition(from, to, cause, actor);
        }

        if (cause != null && WEBHOOK_CAUSES.contains(cause)
                && !PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)) {
            rejectContextualTransition(from, to, cause, actor);
        }
        if (PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                && !validWebhookCause(from, to, cause)) {
            rejectContextualTransition(from, to, cause, actor);
        }
        if (cause != null && RESOLVER_CAUSES.contains(cause)
                && !PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)) {
            rejectContextualTransition(from, to, cause, actor);
        }
        if (PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                && !validResolverCause(from, to, cause)) {
            rejectContextualTransition(from, to, cause, actor);
        }
        assertTransition(from, to, cause);
    }

    private boolean validResolverCause(PaymentState from, PaymentState to, String cause) {
        return ((from == PaymentState.AUTH_PENDING || from == PaymentState.CAPTURE_PENDING)
                && to == PaymentState.UNKNOWN
                && PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED.equals(cause))
                || (from == PaymentState.UNKNOWN && to == PaymentState.AUTHORISED
                && (PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER.equals(cause)
                || PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER.equals(cause)))
                || (from == PaymentState.CAPTURE_PENDING && to == PaymentState.AUTHORISED
                && PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER.equals(cause))
                || (from == PaymentState.UNKNOWN && to == PaymentState.FAILED
                && PaymentTransitionConstants.CAUSE_AUTH_DECLINED_BY_RESOLVER.equals(cause))
                || ((from == PaymentState.UNKNOWN || from == PaymentState.CAPTURE_PENDING)
                && to == PaymentState.CAPTURED
                && PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER.equals(cause))
                || (from == PaymentState.UNKNOWN && to == PaymentState.MANUAL_REVIEW
                && PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT.equals(cause));
    }

    private boolean validWebhookCause(PaymentState from, PaymentState to, String cause) {
        if (from == PaymentState.AUTH_PENDING && to == PaymentState.AUTHORISED) {
            return PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_APPROVED.equals(cause);
        }
        if ((from == PaymentState.AUTH_PENDING || from == PaymentState.UNKNOWN)
                && to == PaymentState.FAILED) {
            return (from == PaymentState.AUTH_PENDING
                    && PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_DECLINED.equals(cause))
                    || (from == PaymentState.UNKNOWN
                    && PaymentTransitionConstants.CAUSE_WEBHOOK_AUTH_DECLINED.equals(cause));
        }
        if (from == PaymentState.CAPTURE_PENDING && to == PaymentState.CAPTURED) {
            return PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_SUCCEEDED.equals(cause);
        }
        if (from == PaymentState.UNKNOWN && to == PaymentState.CAPTURED) {
            return PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_CONFIRMED.equals(cause);
        }
        if (from == PaymentState.CAPTURE_PENDING && to == PaymentState.AUTHORISED) {
            return PaymentTransitionConstants.CAUSE_CAPTURE_FAILED.equals(cause);
        }
        return false;
    }

    private void rejectContextualTransition(PaymentState from, PaymentState to, String cause, String actor) {
        log.warn("Rejected contextual payment state transition from={} to={} cause={} actor={}",
                from, to, cause, actor);
        throw new IllegalStateTransitionException(
                "Transition from " + from + " to " + to + " requires its designated actor and cause"
        );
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

    public boolean isMonotonicProgression(
            PaymentState current,
            PaymentState incoming,
            String cause,
            String actor
    ) {
        if (current == PaymentState.CAPTURE_PENDING && incoming == PaymentState.AUTHORISED) {
            return (PaymentTransitionConstants.ACTOR_CAPTURE_FLOW.equals(actor)
                    && cause != null && CAPTURE_ROLLBACK_CAUSES.contains(cause))
                    || (PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                    && PaymentTransitionConstants.CAUSE_CAPTURE_FAILED.equals(cause))
                    || (PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER.equals(cause));
        }
        if (current == PaymentState.UNKNOWN && incoming == PaymentState.AUTHORISED) {
            return (PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                    && (PaymentTransitionConstants.CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED.equals(cause)
                    || PaymentTransitionConstants.CAUSE_CAPTURE_FAILED.equals(cause)))
                    || (PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && (PaymentTransitionConstants.CAUSE_AUTH_CONFIRMED_BY_RESOLVER.equals(cause)
                    || PaymentTransitionConstants.CAUSE_CAPTURE_DECLINED_BY_RESOLVER.equals(cause)));
        }
        if (current == PaymentState.UNKNOWN && incoming == PaymentState.FAILED) {
            return PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                    && PaymentTransitionConstants.CAUSE_WEBHOOK_AUTH_DECLINED.equals(cause)
                    || PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && PaymentTransitionConstants.CAUSE_AUTH_DECLINED_BY_RESOLVER.equals(cause);
        }
        if (current == PaymentState.CAPTURE_PENDING && incoming == PaymentState.CAPTURED) {
            return (PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                    && PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_SUCCEEDED.equals(cause))
                    || (PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER.equals(cause));
        }
        if (current == PaymentState.UNKNOWN && incoming == PaymentState.CAPTURED) {
            return (PaymentTransitionConstants.ACTOR_WEBHOOK.equals(actor)
                    && PaymentTransitionConstants.CAUSE_WEBHOOK_CAPTURE_CONFIRMED.equals(cause))
                    || (PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && PaymentTransitionConstants.CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER.equals(cause));
        }
        if (current == PaymentState.UNKNOWN && incoming == PaymentState.MANUAL_REVIEW) {
            return PaymentTransitionConstants.ACTOR_RESOLVER.equals(actor)
                    && PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT.equals(cause);
        }
        return isMonotonicProgression(current, incoming);
    }

    public Map<PaymentState, Set<PaymentState>> transitionTable() {
        return TRANSITIONS;
    }
}
