package com.payroute.intent;

import com.payroute.psp.AuthRequest;
import com.payroute.psp.CaptureRequest;
import com.payroute.psp.CaptureResult;
import com.payroute.psp.PspAdapter;
import com.payroute.psp.PspAdapterRegistry;
import com.payroute.psp.PspCircuitBreakers;
import com.payroute.psp.PspEnquiryResult;
import com.payroute.psp.PspResult;
import com.payroute.webhook.WebhookDecisionApplier;
import com.payroute.webhook.WebhookDecisionEngine;
import com.payroute.webhook.WebhookProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.DoubleSupplier;

@Service
public class PaymentResolver {

    private static final Logger log = LoggerFactory.getLogger(PaymentResolver.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ResolverProperties properties;
    private final Clock clock;
    private final PspAdapterRegistry adapters;
    private final PspCircuitBreakers circuitBreakers;
    private final WebhookProcessor webhookProcessor;
    private final WebhookDecisionEngine decisionEngine;
    private final WebhookDecisionApplier decisionApplier;
    private final PaymentStateMachine stateMachine;
    private final DoubleSupplier jitterSource;

    public PaymentResolver(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            ResolverProperties properties,
            Clock clock,
            PspAdapterRegistry adapters,
            PspCircuitBreakers circuitBreakers,
            WebhookProcessor webhookProcessor,
            WebhookDecisionEngine decisionEngine,
            WebhookDecisionApplier decisionApplier,
            PaymentStateMachine stateMachine,
            DoubleSupplier jitterSource
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.properties = properties;
        this.clock = clock;
        this.adapters = adapters;
        this.circuitBreakers = circuitBreakers;
        this.webhookProcessor = webhookProcessor;
        this.decisionEngine = decisionEngine;
        this.decisionApplier = decisionApplier;
        this.stateMachine = stateMachine;
        this.jitterSource = jitterSource;
    }

    @Scheduled(fixedDelayString = "${payroute.resolver.poll-interval:30s}")
    public void runScheduledCycle() {
        if (properties.isEnabled()) {
            runOnce();
        }
    }

    public int runOnce() {
        List<UUID> attemptIds = claimBatch();
        for (UUID attemptId : attemptIds) {
            processClaim(attemptId);
        }
        return attemptIds.size();
    }

    public Duration backoffFor(int resolutionCount) {
        int exponent = Math.min(Math.max(0, resolutionCount), 30);
        double exponentialMillis = properties.getBackoffBase().toMillis() * Math.pow(2, exponent);
        double cappedMillis = Math.min(properties.getBackoffMax().toMillis(), exponentialMillis);
        double sample = Math.max(0, Math.min(1, jitterSource.getAsDouble()));
        double jitteredMillis = cappedMillis * (0.75 + sample * 0.5);
        return Duration.ofMillis(Math.max(1, Math.min(properties.getBackoffMax().toMillis(), (long) jitteredMillis)));
    }

    private List<UUID> claimBatch() {
        return transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            List<UUID> ids = jdbcTemplate.query(
                    """
                    WITH candidates AS (
                        SELECT a.id
                        FROM payment_attempt a
                        JOIN payment_intent i ON i.id = a.intent_id
                        WHERE a.state IN ('PENDING', 'UNKNOWN')
                          AND i.state IN ('AUTH_PENDING', 'CAPTURE_PENDING', 'UNKNOWN')
                          AND (a.next_resolution_at IS NULL OR a.next_resolution_at <= ?)
                          AND (a.lease_until IS NULL OR a.lease_until <= ?)
                          AND a.started_at <= ?
                          AND (a.state <> 'PENDING' OR a.started_at <= ?)
                        ORDER BY COALESCE(a.next_resolution_at, a.started_at), a.started_at
                        LIMIT ?
                        FOR UPDATE OF a SKIP LOCKED
                    )
                    UPDATE payment_attempt a
                    SET lease_until = ?
                    FROM candidates c
                    WHERE a.id = c.id
                    RETURNING a.id
                    """,
                    (row, rowNum) -> row.getObject(1, UUID.class),
                    Timestamp.from(now),
                    Timestamp.from(now),
                    Timestamp.from(now),
                    Timestamp.from(now.minus(properties.getMinAge())),
                    properties.getBatchSize(),
                    Timestamp.from(now.plus(properties.getLeaseDuration()))
            );
            return new ArrayList<>(ids);
        });
    }

    private void processClaim(UUID attemptId) {
        Candidate candidate = loadCandidate(attemptId);
        if (candidate == null) {
            return;
        }
        if (candidate.intentState() == PaymentState.AUTH_PENDING
                || candidate.intentState() == PaymentState.CAPTURE_PENDING) {
            markCrashRecovery(candidate);
            candidate = loadCandidate(attemptId);
            if (candidate == null) {
                return;
            }
        }

        Duration age = Duration.between(candidate.startedAt(), clock.instant());
        if (age.compareTo(properties.getUnresolvedWindow()) > 0) {
            moveToManualReview(candidate);
            circuitBreakers.recordResolverOutcome("manual_review");
            return;
        }

        PspAdapter adapter = adapters.find(candidate.psp()).orElse(null);
        if (adapter == null) {
            throw new IllegalStateException(
                    "Unresolved attempt references an unregistered PSP: " + candidate.psp()
            );
        }
        Candidate claimed = candidate;
        PspCircuitBreakers.Call<PspEnquiryResult> enquiry = circuitBreakers.enquire(
                claimed.psp(),
                () -> claimed.operation().equals("AUTH")
                        ? adapter.enquireAuthorization(claimed.idempotencyKey())
                        : adapter.enquireCapture(claimed.idempotencyKey())
        );
        if (!enquiry.attempted()) {
            reschedule(candidate, properties.getPollInterval(), false);
            circuitBreakers.recordResolverOutcome("breaker_open");
            return;
        }

        PspEnquiryResult result = enquiry.result();
        if (result instanceof PspEnquiryResult.AuthorizationFound found) {
            applyFound(candidate, found.result());
            return;
        }
        if (result instanceof PspEnquiryResult.CaptureFound found) {
            applyFound(candidate, found.result());
            return;
        }
        if (result instanceof PspEnquiryResult.NotFound) {
            if (age.compareTo(properties.getMinAge()) >= 0) {
                resend(candidate, adapter);
            } else {
                reschedule(candidate, properties.getPollInterval(), true);
                circuitBreakers.recordResolverOutcome("not_found_within_grace");
            }
            return;
        }
        PspEnquiryResult.Unavailable unavailable = (PspEnquiryResult.Unavailable) result;
        reschedule(candidate, backoffFor(candidate.resolutionCount()), true);
        circuitBreakers.recordResolverOutcome("enquiry_unavailable");
        log.info("Resolver status enquiry unavailable attemptId={} psp={} reason={}",
                candidate.id(), candidate.psp(), unavailable.reason());
    }

    private void resend(Candidate candidate, PspAdapter adapter) {
        if ("AUTH".equals(candidate.operation())) {
            AuthRequest request = new AuthRequest(
                    candidate.intentId().toString(),
                    candidate.amountMinor(),
                    candidate.currency()
            );
            if (!request.requestHash().equals(candidate.requestHash())) {
                requestHashMismatch(candidate);
                return;
            }
            PspCircuitBreakers.Call<PspResult> call = circuitBreakers.authorize(
                    candidate.psp(),
                    () -> adapter.authorise(request, candidate.idempotencyKey())
            );
            if (!call.attempted()) {
                reschedule(candidate, properties.getPollInterval(), false);
                circuitBreakers.recordResolverOutcome("breaker_open");
            } else if (call.result() instanceof PspResult.Approved
                    || call.result() instanceof PspResult.Declined) {
                applyFound(candidate, call.result());
            } else {
                reschedule(candidate, backoffFor(candidate.resolutionCount()), true);
                circuitBreakers.recordResolverOutcome("resend_unresolved");
            }
            return;
        }

        if (candidate.authorizationRef() == null || candidate.authorizationRef().isBlank()) {
            requestHashMismatch(candidate);
            return;
        }
        CaptureRequest request = new CaptureRequest(
                candidate.authorizationRef(),
                candidate.amountMinor(),
                candidate.idempotencyKey()
        );
        if (!request.requestHash().equals(candidate.requestHash())) {
            requestHashMismatch(candidate);
            return;
        }
        PspCircuitBreakers.Call<CaptureResult> call = circuitBreakers.capture(
                candidate.psp(),
                () -> adapter.capture(request)
        );
        if (!call.attempted()) {
            reschedule(candidate, properties.getPollInterval(), false);
            circuitBreakers.recordResolverOutcome("breaker_open");
        } else if (call.result() instanceof CaptureResult.Captured
                || call.result() instanceof CaptureResult.Declined) {
            applyFound(candidate, call.result());
        } else {
            reschedule(candidate, backoffFor(candidate.resolutionCount()), true);
            circuitBreakers.recordResolverOutcome("resend_unresolved");
        }
    }

    private void requestHashMismatch(Candidate candidate) {
        log.error("Resolver refused resend because canonical request hash differs attemptId={} psp={}",
                candidate.id(), candidate.psp());
        reschedule(candidate, backoffFor(candidate.resolutionCount()), true);
        circuitBreakers.recordResolverOutcome("request_hash_mismatch");
    }

    private void applyFound(Candidate candidate, PspResult result) {
        String outcome = applyResolution(candidate, result);
        circuitBreakers.recordResolverOutcome(outcome);
    }

    private void applyFound(Candidate candidate, CaptureResult result) {
        String outcome = applyResolution(candidate, result);
        circuitBreakers.recordResolverOutcome(outcome);
    }

    private String applyResolution(Candidate candidate, Object result) {
        return transactionTemplate.execute(status -> {
            PaymentState currentState = jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ? FOR UPDATE",
                    (row, rowNum) -> PaymentState.valueOf(row.getString(1)),
                    candidate.intentId()
            );
            WebhookDecisionEngine.AttemptSnapshot attempt =
                    webhookProcessor.findAttempt(candidate.psp(), candidate.idempotencyKey());
            if (attempt == null) {
                throw new IllegalStateException("Claimed resolver attempt disappeared: " + candidate.id());
            }
            if (currentState != PaymentState.UNKNOWN
                    && currentState != PaymentState.AUTH_PENDING
                    && currentState != PaymentState.CAPTURE_PENDING) {
                clearLease(candidate.id());
                return "already_applied";
            }
            WebhookDecisionEngine.Decision decision;
            if (result instanceof PspResult authResult) {
                decision = decisionEngine.decideResolution(attempt, authResult);
            } else {
                decision = decisionEngine.decideResolution(attempt, (CaptureResult) result);
            }
            if (!"APPLIED".equals(decision.outcome())) {
                clearLease(candidate.id());
                return decision.outcome().toLowerCase(java.util.Locale.ROOT);
            }
            decisionApplier.apply(
                    attempt,
                    decision,
                    clock.instant(),
                    PaymentTransitionConstants.ACTOR_RESOLVER
            );
            return "resolved";
        });
    }

    private void markCrashRecovery(Candidate candidate) {
        transactionTemplate.executeWithoutResult(status -> {
            PaymentState state = jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ? FOR UPDATE",
                    (row, rowNum) -> PaymentState.valueOf(row.getString(1)),
                    candidate.intentId()
            );
            if (state != PaymentState.AUTH_PENDING && state != PaymentState.CAPTURE_PENDING) {
                return;
            }
            stateMachine.assertTransition(
                    state,
                    PaymentState.UNKNOWN,
                    PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED,
                    PaymentTransitionConstants.ACTOR_RESOLVER
            );
            Instant now = clock.instant();
            int intentUpdated = jdbcTemplate.update(
                    """
                    UPDATE payment_intent
                    SET state = 'UNKNOWN', version = version + 1, updated_at = ?
                    WHERE id = ? AND state = ?
                    """,
                    Timestamp.from(now),
                    candidate.intentId(),
                    state.name()
            );
            if (intentUpdated != 1) {
                return;
            }
            jdbcTemplate.update(
                    """
                    UPDATE payment_attempt
                    SET state = 'UNKNOWN', error_code = ?, outcome = 'crash_recovery_detected'
                    WHERE id = ? AND state = 'PENDING'
                    """,
                    PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED,
                    candidate.id()
            );
            insertTransition(candidate.intentId(), state, PaymentState.UNKNOWN,
                    PaymentTransitionConstants.CAUSE_CRASH_RECOVERY_DETECTED, now);
        });
    }

    private void moveToManualReview(Candidate candidate) {
        transactionTemplate.executeWithoutResult(status -> {
            PaymentState state = jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ? FOR UPDATE",
                    (row, rowNum) -> PaymentState.valueOf(row.getString(1)),
                    candidate.intentId()
            );
            if (state != PaymentState.UNKNOWN) {
                clearLease(candidate.id());
                return;
            }
            stateMachine.assertTransition(
                    state,
                    PaymentState.MANUAL_REVIEW,
                    PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT,
                    PaymentTransitionConstants.ACTOR_RESOLVER
            );
            Instant now = clock.instant();
            jdbcTemplate.update(
                    """
                    UPDATE payment_intent
                    SET state = 'MANUAL_REVIEW', version = version + 1, updated_at = ?
                    WHERE id = ? AND state = 'UNKNOWN'
                    """,
                    Timestamp.from(now),
                    candidate.intentId()
            );
            insertTransition(candidate.intentId(), state, PaymentState.MANUAL_REVIEW,
                    PaymentTransitionConstants.CAUSE_UNRESOLVED_TIMEOUT, now);
            clearLease(candidate.id());
        });
    }

    private void insertTransition(
            UUID intentId,
            PaymentState from,
            PaymentState to,
            String cause,
            Instant at
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO state_transition (id, intent_id, from_state, to_state, cause, actor, at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                intentId,
                from.name(),
                to.name(),
                cause,
                PaymentTransitionConstants.ACTOR_RESOLVER,
                Timestamp.from(at)
        );
    }

    private void reschedule(Candidate candidate, Duration delay, boolean incrementCount) {
        Instant now = clock.instant();
        jdbcTemplate.update(
                """
                UPDATE payment_attempt
                SET resolution_count = resolution_count + ?,
                last_resolution_at = CASE WHEN ? THEN ? ELSE last_resolution_at END,
                    next_resolution_at = ?,
                    lease_until = NULL
                WHERE id = ? AND state IN ('PENDING', 'UNKNOWN')
                """,
                incrementCount ? 1 : 0,
                incrementCount,
                Timestamp.from(now),
                Timestamp.from(now.plus(delay)),
                candidate.id()
        );
    }

    private void clearLease(UUID attemptId) {
        jdbcTemplate.update(
                "UPDATE payment_attempt SET lease_until = NULL, next_resolution_at = NULL WHERE id = ?",
                attemptId
        );
    }

    private Candidate loadCandidate(UUID attemptId) {
        List<Candidate> rows = jdbcTemplate.query(
                """
                SELECT a.id, a.intent_id, a.psp, a.psp_idempotency_key, a.operation,
                       a.state AS attempt_state, a.started_at, a.request_hash, a.resolution_count,
                       i.state AS intent_state, i.amount_minor, i.currency,
                       (
                           SELECT auth.psp_ref FROM payment_attempt auth
                           WHERE auth.intent_id = i.id AND auth.operation = 'AUTH' AND auth.state = 'SUCCEEDED'
                           ORDER BY auth.attempt_no DESC LIMIT 1
                       ) AS authorization_ref
                FROM payment_attempt a
                JOIN payment_intent i ON i.id = a.intent_id
                WHERE a.id = ?
                """,
                (row, rowNum) -> new Candidate(
                        row.getObject("id", UUID.class),
                        row.getObject("intent_id", UUID.class),
                        row.getString("psp"),
                        row.getString("psp_idempotency_key"),
                        row.getString("operation"),
                        row.getString("attempt_state"),
                        row.getTimestamp("started_at").toInstant(),
                        row.getString("request_hash"),
                        row.getInt("resolution_count"),
                        PaymentState.valueOf(row.getString("intent_state")),
                        row.getLong("amount_minor"),
                        row.getString("currency"),
                        row.getString("authorization_ref")
                ),
                attemptId
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private record Candidate(
            UUID id,
            UUID intentId,
            String psp,
            String idempotencyKey,
            String operation,
            String attemptState,
            Instant startedAt,
            String requestHash,
            int resolutionCount,
            PaymentState intentState,
            long amountMinor,
            String currency,
            String authorizationRef
    ) {
    }
}
