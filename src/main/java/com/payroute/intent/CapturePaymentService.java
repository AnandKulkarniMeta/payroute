package com.payroute.intent;

import com.payroute.common.ConflictException;
import com.payroute.common.ResourceNotFoundException;
import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.ledger.LedgerEntryType;
import com.payroute.ledger.LedgerService;
import com.payroute.ledger.LedgerSide;
import com.payroute.ledger.PostEntryCommand;
import com.payroute.psp.CaptureRequest;
import com.payroute.psp.CaptureResult;
import com.payroute.psp.PspAdapter;
import com.payroute.psp.PspAdapterRegistry;
import com.payroute.psp.PspCircuitBreakers;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class CapturePaymentService {

    private static final Logger log = LoggerFactory.getLogger(CapturePaymentService.class);

    private final PaymentIntentRepository intentRepository;
    private final PaymentAttemptRepository attemptRepository;
    private final StateTransitionRepository transitionRepository;
    private final PaymentStateMachine stateMachine;
    private final PspAdapterRegistry adapterRegistry;
    private final PspCircuitBreakers circuitBreakers;
    private final CaptureFlowHooks hooks;
    private final JdbcTemplate jdbcTemplate;
    private final LedgerService ledgerService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @PersistenceContext
    private EntityManager entityManager;

    public CapturePaymentService(
            PaymentIntentRepository intentRepository,
            PaymentAttemptRepository attemptRepository,
            StateTransitionRepository transitionRepository,
            PaymentStateMachine stateMachine,
            PspAdapterRegistry adapterRegistry,
            PspCircuitBreakers circuitBreakers,
            CaptureFlowHooks hooks,
            JdbcTemplate jdbcTemplate,
            LedgerService ledgerService,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.intentRepository = intentRepository;
        this.attemptRepository = attemptRepository;
        this.transitionRepository = transitionRepository;
        this.stateMachine = stateMachine;
        this.adapterRegistry = adapterRegistry;
        this.circuitBreakers = circuitBreakers;
        this.hooks = hooks;
        this.jdbcTemplate = jdbcTemplate;
        this.ledgerService = ledgerService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public CaptureIntentResult capture(UUID intentId, UUID merchantId) {
        CaptureDecision decision = transactionTemplate.execute(status -> prepare(intentId, merchantId));
        if (decision.response() != null) {
            return decision.response();
        }

        PreparedCapture capture = decision.capture();
        hooks.afterAttemptRecorded(capture.intentId(), capture.attemptId());
        log.info("PSP capture call started intentId={} attemptId={} psp={}",
                capture.intentId(), capture.attemptId(), capture.psp());
        CaptureResult result = circuitBreakers.capture(
                capture.psp(),
                () -> capture.adapter().capture(capture.request())
        ).result();
        log.info("PSP capture result classified intentId={} attemptId={} outcome={}",
                capture.intentId(), capture.attemptId(), result.getClass().getSimpleName());

        hooks.beforeSettlement();
        return transactionTemplate.execute(status -> complete(capture, result));
    }

    private CaptureDecision prepare(UUID intentId, UUID merchantId) {
        PaymentIntentEntity intent = loadIntent(intentId, merchantId);
        if (intent.getState() != PaymentState.AUTHORISED) {
            return CaptureDecision.response(currentResponse(intent));
        }

        PaymentAttemptEntity authorization = attemptRepository
                .findFirstByIntentIdAndOperationAndStateOrderByAttemptNoDesc(
                        intentId,
                        "AUTH",
                        "SUCCEEDED"
                )
                .orElseThrow(() -> new ConflictException(
                        "authorization_attempt_missing",
                        "No successful authorization attempt is available for capture"
                ));
        if (authorization.getPspRef() == null || authorization.getPspRef().isBlank()) {
            throw new ConflictException(
                    "authorization_reference_missing",
                    "The successful authorization has no PSP reference"
            );
        }
        PspAdapter adapter = adapterRegistry.find(authorization.getPsp())
                .orElseThrow(() -> new ConflictException(
                        "capture_psp_unavailable",
                        "The authorizing PSP adapter is unavailable"
                ));

        stateMachine.assertTransition(PaymentState.AUTHORISED, PaymentState.CAPTURE_PENDING);
        int attemptNo = Math.toIntExact(
                attemptRepository.countByIntentIdAndOperation(intentId, "CAPTURE") + 1
        );
        String idempotencyKey = "payroute-" + intentId + "-capture-" + attemptNo;
        CaptureRequest request = new CaptureRequest(
                authorization.getPspRef(),
                intent.getAmountMinor(),
                idempotencyKey
        );
        Instant now = clock.instant();
        long expectedVersion = intent.getVersion() + 1;
        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = 'CAPTURE_PENDING', failure_code = NULL,
                    version = version + 1, updated_at = ?
                WHERE id = ? AND state = 'AUTHORISED' AND version = ?
                """,
                Timestamp.from(now),
                intentId,
                intent.getVersion()
        );
        if (updated == 0) {
            return CaptureDecision.response(currentResponse(loadIntent(intentId, merchantId)));
        }

        UUID attemptId = UUID.randomUUID();
        attemptRepository.saveAndFlush(new PaymentAttemptEntity(
                attemptId,
                intentId,
                attemptNo,
                authorization.getPsp(),
                idempotencyKey,
                "CAPTURE",
                "PENDING",
                request.requestHash(),
                now
        ));
        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(),
                intentId,
                PaymentState.AUTHORISED,
                PaymentState.CAPTURE_PENDING,
                PaymentTransitionConstants.CAUSE_CAPTURE_STARTED,
                PaymentTransitionConstants.ACTOR_CAPTURE_FLOW,
                now
        ));
        log.info("Capture attempt recorded intentId={} attemptId={} attemptNo={} requestHash={}",
                intentId, attemptId, attemptNo, request.requestHash());
        return CaptureDecision.call(new PreparedCapture(
                intentId,
                attemptId,
                merchantId,
                intent.getCurrency(),
                authorization.getPsp(),
                request,
                adapter,
                expectedVersion
        ));
    }

    private CaptureIntentResult complete(PreparedCapture capture, CaptureResult result) {
        Completion completion = completionFor(result, capture.attemptId());
        stateMachine.assertTransition(
                PaymentState.CAPTURE_PENDING,
                completion.intentState(),
                completion.transitionCause(),
                PaymentTransitionConstants.ACTOR_CAPTURE_FLOW
        );
        Instant finishedAt = clock.instant();
        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = ?, failure_code = NULL, captured_attempt_id = ?,
                    version = version + 1, updated_at = ?
                WHERE id = ? AND version = ? AND state = 'CAPTURE_PENDING'
                """,
                completion.intentState().name(),
                completion.capturedAttemptId(),
                Timestamp.from(finishedAt),
                capture.intentId(),
                capture.expectedVersion()
        );
        if (updated == 0) {
            entityManager.clear();
            PaymentIntentEntity current = loadIntent(capture.intentId(), capture.merchantId());
            if (current.getState() == completion.intentState()) {
                log.info("Capture settlement lost race to matching state intentId={} attemptId={} state={}",
                        capture.intentId(), capture.attemptId(), current.getState());
                return response(current);
            }
            log.error("Capture result was not committed because intent changed intentId={} attemptId={}",
                    capture.intentId(), capture.attemptId());
            return currentResponse(current);
        }

        int attemptUpdated = jdbcTemplate.update(
                """
                UPDATE payment_attempt
                SET state = ?, psp_ref = ?, error_code = ?, outcome = ?, finished_at = ?
                WHERE id = ? AND operation = 'CAPTURE' AND state = 'PENDING'
                """,
                completion.attemptState(),
                completion.pspRef(),
                completion.errorCode(),
                completion.outcome(),
                Timestamp.from(finishedAt),
                capture.attemptId()
        );
        if (attemptUpdated != 1) {
            throw new IllegalStateException("Pending capture attempt disappeared: " + capture.attemptId());
        }

        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(),
                capture.intentId(),
                PaymentState.CAPTURE_PENDING,
                completion.intentState(),
                completion.transitionCause(),
                PaymentTransitionConstants.ACTOR_CAPTURE_FLOW,
                finishedAt
        ));

        if (result instanceof CaptureResult.Captured) {
            ledgerService.post(new PostEntryCommand(
                    "capture:" + capture.intentId(),
                    capture.intentId(),
                    LedgerEntryType.CAPTURE,
                    capture.currency(),
                    null,
                    PaymentTransitionConstants.CAUSE_CAPTURE_SUCCEEDED,
                    null,
                    List.of(
                            new PostEntryCommand.Line(
                                    "PSP_RECEIVABLE:" + capture.psp() + ":" + capture.currency(),
                                    LedgerSide.DEBIT,
                                    capture.request().amountMinor()
                            ),
                            new PostEntryCommand.Line(
                                    "MERCHANT_PAYABLE:" + capture.merchantId() + ":" + capture.currency(),
                                    LedgerSide.CREDIT,
                                    capture.request().amountMinor()
                            )
                    )
            ));
        }

        entityManager.clear();
        PaymentIntentEntity settled = loadIntent(capture.intentId(), capture.merchantId());
        return response(settled);
    }

    private PaymentIntentEntity loadIntent(UUID intentId, UUID merchantId) {
        entityManager.clear();
        return intentRepository.findByIdAndMerchantId(intentId, merchantId)
                .orElseThrow(() -> new ResourceNotFoundException("intent_not_found", "Payment intent not found"));
    }

    private CaptureIntentResult currentResponse(PaymentIntentEntity intent) {
        if (intent.getState() == PaymentState.CAPTURED) {
            return response(intent);
        }
        if (intent.getState() == PaymentState.UNKNOWN) {
            boolean captureIsUnknown = attemptRepository
                    .findFirstByIntentIdAndOperationAndStateOrderByAttemptNoDesc(
                            intent.getId(),
                            "CAPTURE",
                            "UNKNOWN"
                    )
                    .isPresent();
            if (captureIsUnknown) {
                return response(intent);
            }
        }
        if (intent.getState() == PaymentState.CAPTURE_PENDING) {
            throw new ConflictException(
                    "capture_in_progress",
                    "A capture is already in progress; retrieve the payment intent state"
            );
        }
        throw new ConflictException(
                "invalid_state",
                "Payment intent cannot be captured from state " + intent.getState()
        );
    }

    private CaptureIntentResult response(PaymentIntentEntity intent) {
        List<StateTransitionEntity> transitions =
                transitionRepository.findByIntentIdOrderByAtAscIdAsc(intent.getId());
        List<PaymentAttemptEntity> attempts =
                attemptRepository.findByIntentIdOrderByStartedAtAsc(intent.getId());
        PaymentIntentView view = IntentModels.PaymentIntentView.from(intent, transitions, attempts);
        return new CaptureIntentResult(intent.getState() == PaymentState.UNKNOWN ? 202 : 200, view);
    }

    private Completion completionFor(CaptureResult result, UUID attemptId) {
        if (result instanceof CaptureResult.Captured captured) {
            return new Completion(
                    PaymentState.CAPTURED,
                    "CAPTURED",
                    captured.pspCaptureRef(),
                    null,
                    "captured",
                    PaymentTransitionConstants.CAUSE_CAPTURE_SUCCEEDED,
                    attemptId
            );
        }
        if (result instanceof CaptureResult.Declined declined) {
            return new Completion(
                    PaymentState.AUTHORISED,
                    "DECLINED",
                    null,
                    declined.code(),
                    "declined",
                    PaymentTransitionConstants.CAUSE_CAPTURE_FAILED,
                    null
            );
        }
        if (result instanceof CaptureResult.RejectedBeforeSend rejected) {
            return new Completion(
                    PaymentState.AUTHORISED,
                    "REJECTED",
                    null,
                    rejected.reason(),
                    "rejected_before_send",
                    PaymentTransitionConstants.CAUSE_CAPTURE_NOT_SENT,
                    null
            );
        }
        CaptureResult.Unknown unknown = (CaptureResult.Unknown) result;
        return new Completion(
                PaymentState.UNKNOWN,
                "UNKNOWN",
                null,
                unknown.reason(),
                "unknown",
                PaymentTransitionConstants.CAUSE_CAPTURE_UNKNOWN,
                null
        );
    }

    private record CaptureDecision(PreparedCapture capture, CaptureIntentResult response) {
        static CaptureDecision call(PreparedCapture capture) {
            return new CaptureDecision(capture, null);
        }

        static CaptureDecision response(CaptureIntentResult response) {
            return new CaptureDecision(null, response);
        }
    }

    private record PreparedCapture(
            UUID intentId,
            UUID attemptId,
            UUID merchantId,
            String currency,
            String psp,
            CaptureRequest request,
            PspAdapter adapter,
            long expectedVersion
    ) {
    }

    private record Completion(
            PaymentState intentState,
            String attemptState,
            String pspRef,
            String errorCode,
            String outcome,
            String transitionCause,
            UUID capturedAttemptId
    ) {
    }
}
