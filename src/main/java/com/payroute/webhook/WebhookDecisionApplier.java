package com.payroute.webhook;

import com.payroute.intent.PaymentState;
import com.payroute.intent.PaymentStateMachine;
import com.payroute.intent.PaymentTransitionConstants;
import com.payroute.ledger.LedgerEntryType;
import com.payroute.ledger.LedgerService;
import com.payroute.ledger.LedgerSide;
import com.payroute.ledger.PostEntryCommand;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class WebhookDecisionApplier {

    private final JdbcTemplate jdbcTemplate;
    private final PaymentStateMachine stateMachine;
    private final LedgerService ledgerService;
    private final WebhookProcessingHooks hooks;

    public WebhookDecisionApplier(
            JdbcTemplate jdbcTemplate,
            PaymentStateMachine stateMachine,
            LedgerService ledgerService,
            WebhookProcessingHooks hooks
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.stateMachine = stateMachine;
        this.ledgerService = ledgerService;
        this.hooks = hooks;
    }

    public void apply(
            WebhookDecisionEngine.AttemptSnapshot attempt,
            WebhookDecisionEngine.Decision decision,
            Instant processedAt,
            String actor
    ) {
        stateMachine.assertTransition(
                attempt.intentState(),
                decision.targetIntentState(),
                decision.transitionCause(),
                actor
        );
        int intentUpdated;
        if (decision.targetIntentState() == PaymentState.CAPTURED) {
            intentUpdated = jdbcTemplate.update(
                    """
                    UPDATE payment_intent
                    SET state = ?, failure_code = ?, captured_attempt_id = ?,
                        version = version + 1, updated_at = ?
                    WHERE id = ? AND state = ? AND version = ?
                    """,
                    decision.targetIntentState().name(),
                    decision.failureCode(),
                    decision.attemptId(),
                    Timestamp.from(processedAt),
                    attempt.intentId(),
                    attempt.intentState().name(),
                    attempt.version()
            );
        } else {
            intentUpdated = jdbcTemplate.update(
                    """
                    UPDATE payment_intent
                    SET state = ?, failure_code = ?, version = version + 1, updated_at = ?
                    WHERE id = ? AND state = ? AND version = ?
                    """,
                    decision.targetIntentState().name(),
                    decision.failureCode(),
                    Timestamp.from(processedAt),
                    attempt.intentId(),
                    attempt.intentState().name(),
                    attempt.version()
            );
        }
        if (intentUpdated != 1) {
            throw new StateChangedException();
        }

        int attemptUpdated = jdbcTemplate.update(
                """
                UPDATE payment_attempt
                SET state = ?, psp_ref = ?, error_code = ?, outcome = ?, finished_at = ?,
                    lease_until = NULL, next_resolution_at = NULL
                WHERE id = ? AND state = ? AND psp_ref IS NOT DISTINCT FROM ?
                """,
                decision.targetAttemptState(),
                decision.pspRef(),
                decision.errorCode(),
                decision.attemptOutcome(),
                Timestamp.from(processedAt),
                attempt.attemptId(),
                attempt.attemptState(),
                attempt.pspRef()
        );
        if (attemptUpdated != 1) {
            throw new StateChangedException();
        }

        jdbcTemplate.update(
                """
                INSERT INTO state_transition (id, intent_id, from_state, to_state, cause, actor, at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                attempt.intentId(),
                attempt.intentState().name(),
                decision.targetIntentState().name(),
                decision.transitionCause(),
                actor,
                Timestamp.from(processedAt)
        );

        if (decision.targetIntentState() == PaymentState.CAPTURED) {
            ledgerService.post(new PostEntryCommand(
                    "capture:" + attempt.intentId(),
                    attempt.intentId(),
                    LedgerEntryType.CAPTURE,
                    attempt.currency(),
                    null,
                    PaymentTransitionConstants.CAUSE_CAPTURE_SUCCEEDED,
                    null,
                    List.of(
                            new PostEntryCommand.Line(
                                    "PSP_RECEIVABLE:" + attempt.psp() + ":" + attempt.currency(),
                                    LedgerSide.DEBIT,
                                    attempt.amountMinor()
                            ),
                            new PostEntryCommand.Line(
                                    "MERCHANT_PAYABLE:" + attempt.merchantId() + ":" + attempt.currency(),
                                    LedgerSide.CREDIT,
                                    attempt.amountMinor()
                            )
                    )
            ));
            hooks.afterLedgerPosted(attempt.intentId());
        }
    }

    public static final class StateChangedException extends RuntimeException {
    }
}
