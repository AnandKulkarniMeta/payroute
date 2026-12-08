package com.payroute.intent;

public final class PaymentTransitionConstants {

    public static final String ACTOR_WEBHOOK = "webhook";
    public static final String ACTOR_CONFIRM_FLOW = "confirm-flow";
    public static final String ACTOR_CAPTURE_FLOW = "capture-flow";
    public static final String ACTOR_RESOLVER = "resolver";

    public static final String CAUSE_INTENT_CREATED = "INTENT_CREATED";
    public static final String CAUSE_NO_ROUTE = "no_route";
    public static final String CAUSE_ROUTE_SELECTED_PREFIX = "route_selected:";
    public static final String CAUSE_AUTHORIZATION_STARTED = "authorization_started";
    public static final String CAUSE_AUTHORIZATION_APPROVED = "authorization_approved";
    public static final String CAUSE_AUTHORIZATION_DECLINED = "authorization_declined";
    public static final String CAUSE_AUTHORIZATION_REJECTED_BEFORE_SEND = "authorization_rejected_before_send";
    public static final String CAUSE_AUTHORIZATION_UNKNOWN = "authorization_unknown";
    public static final String CAUSE_PSP_UNAVAILABLE = "psp_unavailable";
    public static final String CAUSE_CAPTURE_STARTED = "capture_started";
    public static final String CAUSE_CAPTURE_SUCCEEDED = "capture_succeeded";
    public static final String CAUSE_CAPTURE_FAILED = "capture_failed";
    public static final String CAUSE_CAPTURE_NOT_SENT = "capture_not_sent";
    public static final String CAUSE_CAPTURE_UNKNOWN = "capture_unknown";

    public static final String CAUSE_WEBHOOK_AUTHORIZATION_APPROVED = "authorization_approved_by_webhook";
    public static final String CAUSE_WEBHOOK_AUTHORIZATION_CONFIRMED = "auth_confirmed_by_webhook";
    public static final String CAUSE_WEBHOOK_AUTHORIZATION_DECLINED = "authorization_declined_by_webhook";
    public static final String CAUSE_WEBHOOK_AUTH_DECLINED = "auth_declined_by_webhook";
    public static final String CAUSE_WEBHOOK_CAPTURE_SUCCEEDED = "capture_succeeded_by_webhook";
    public static final String CAUSE_WEBHOOK_CAPTURE_CONFIRMED = "capture_confirmed_by_webhook";
    public static final String CAUSE_AUTH_CONFIRMED_BY_RESOLVER = "auth_confirmed_by_resolver";
    public static final String CAUSE_AUTH_DECLINED_BY_RESOLVER = "auth_declined_by_resolver";
    public static final String CAUSE_CAPTURE_CONFIRMED_BY_RESOLVER = "capture_confirmed_by_resolver";
    public static final String CAUSE_CAPTURE_DECLINED_BY_RESOLVER = "capture_declined_by_resolver";
    public static final String CAUSE_CRASH_RECOVERY_DETECTED = "crash_recovery_detected";
    public static final String CAUSE_UNRESOLVED_TIMEOUT = "unresolved_timeout";

    private PaymentTransitionConstants() {
    }
}
