package com.payroute.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentStateMachine;
import com.payroute.intent.PaymentTransitionConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class WebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(WebhookProcessor.class);
    private static final int MAX_STATE_RETRIES = 3;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final WebhookDecisionEngine decisionEngine;
    private final PaymentStateMachine stateMachine;
    private final WebhookDecisionApplier decisionApplier;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final WebhookProcessingHooks hooks;

    public WebhookProcessor(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            WebhookDecisionEngine decisionEngine,
            PaymentStateMachine stateMachine,
            WebhookDecisionApplier decisionApplier,
            ObjectMapper objectMapper,
            Clock clock,
            WebhookProcessingHooks hooks
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.decisionEngine = decisionEngine;
        this.stateMachine = stateMachine;
        this.decisionApplier = decisionApplier;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.hooks = hooks;
    }

    public String process(
            String psp,
            WebhookEventPayload event,
            byte[] rawBody,
            Instant signatureTimestamp,
            Instant eventCreatedAt
    ) {
        for (int attempt = 1; attempt <= MAX_STATE_RETRIES; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        processOnce(psp, event, rawBody, signatureTimestamp, eventCreatedAt));
            } catch (WebhookDecisionApplier.StateChangedException exception) {
                if (attempt == MAX_STATE_RETRIES) {
                    throw new WebhookTransactionException(
                            "Payment state changed during webhook processing after bounded retries",
                            exception
                    );
                }
                log.info("Webhook decision became stale; recalculating eventId={} psp={} retry={}",
                        event.eventId(), psp, attempt);
            }
        }
        throw new IllegalStateException("Webhook retry loop exited unexpectedly");
    }

    private String processOnce(
            String psp,
            WebhookEventPayload event,
            byte[] rawBody,
            Instant signatureTimestamp,
            Instant eventCreatedAt
    ) {
        WebhookDecisionEngine.AttemptSnapshot attempt = findAttempt(psp, event.data().idempotencyKey());
        WebhookDecisionEngine.Decision decision = decisionEngine.decide(event, attempt);
        Instant processedAt = clock.instant();

        if ("APPLIED".equals(decision.outcome())) {
            stateMachine.assertTransition(
                    attempt.intentState(),
                    decision.targetIntentState(),
                    decision.transitionCause(),
                    PaymentTransitionConstants.ACTOR_WEBHOOK
            );
        }

        String payload = new String(rawBody, StandardCharsets.UTF_8);
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO psp_webhook_event (
                    id, psp, event_id, event_type, payload, signature_timestamp,
                    event_created_at, received_at, processed_at, processing_outcome,
                    intent_id, attempt_id, details
                )
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (psp, event_id) DO NOTHING
                """,
                UUID.randomUUID(),
                psp,
                event.eventId(),
                event.type(),
                payload,
                Timestamp.from(signatureTimestamp),
                eventCreatedAt == null ? null : Timestamp.from(eventCreatedAt),
                Timestamp.from(processedAt),
                Timestamp.from(processedAt),
                decision.outcome(),
                decision.intentId(),
                decision.attemptId(),
                decision.details()
        );
        if (inserted == 0) {
            return "DUPLICATE";
        }

        hooks.afterEventInserted(event);

        if ("APPLIED".equals(decision.outcome())) {
            applyDecision(attempt, decision, processedAt);
        } else if ("UNMATCHED".equals(decision.outcome())) {
            log.error("Webhook event has no matching attempt eventId={} psp={}", event.eventId(), psp);
        } else if ("MISMATCH".equals(decision.outcome()) || "CONFLICT".equals(decision.outcome())) {
            log.error("Webhook event was quarantined eventId={} psp={} outcome={} intentId={} attemptId={}",
                    event.eventId(), psp, decision.outcome(), decision.intentId(), decision.attemptId());
        }
        return decision.outcome();
    }

    public WebhookDecisionEngine.AttemptSnapshot findAttempt(String psp, String idempotencyKey) {
        List<WebhookDecisionEngine.AttemptSnapshot> attempts = jdbcTemplate.query(
                """
                SELECT a.id AS attempt_id, a.intent_id, a.psp, a.operation, a.state AS attempt_state,
                       a.psp_ref, a.psp_idempotency_key, a.error_code, i.merchant_id, i.amount_minor, i.currency,
                       i.state AS intent_state, i.version,
                       (
                           SELECT auth.psp_ref
                           FROM payment_attempt auth
                           WHERE auth.intent_id = i.id
                             AND auth.operation = 'AUTH'
                             AND auth.state = 'SUCCEEDED'
                           ORDER BY auth.attempt_no DESC
                           LIMIT 1
                       ) AS successful_authorization_ref
                FROM payment_attempt a
                JOIN payment_intent i ON i.id = a.intent_id
                WHERE a.psp_idempotency_key = ?
                """,
                (resultSet, rowNum) -> new WebhookDecisionEngine.AttemptSnapshot(
                        psp,
                        resultSet.getString("psp"),
                        resultSet.getString("operation"),
                        resultSet.getString("attempt_state"),
                        resultSet.getString("psp_ref"),
                        resultSet.getString("currency"),
                        resultSet.getLong("amount_minor"),
                        resultSet.getObject("intent_id", UUID.class),
                        PaymentState.valueOf(resultSet.getString("intent_state")),
                        resultSet.getString("successful_authorization_ref"),
                        resultSet.getObject("attempt_id", UUID.class),
                        resultSet.getObject("merchant_id", UUID.class),
                        resultSet.getLong("version"),
                        resultSet.getString("psp_idempotency_key")
                ),
                idempotencyKey
        );
        return attempts.isEmpty() ? null : attempts.get(0);
    }

    private void applyDecision(
            WebhookDecisionEngine.AttemptSnapshot attempt,
            WebhookDecisionEngine.Decision decision,
            Instant processedAt
    ) {
        decisionApplier.apply(attempt, decision, processedAt, PaymentTransitionConstants.ACTOR_WEBHOOK);
    }

    public static final class WebhookTransactionException extends RuntimeException {
        WebhookTransactionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
