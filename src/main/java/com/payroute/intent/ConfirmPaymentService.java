package com.payroute.intent;

import com.payroute.common.ConflictException;
import com.payroute.common.ResourceNotFoundException;
import com.payroute.intent.IntentModels.ConfirmIntentResult;
import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.psp.AuthRequest;
import com.payroute.psp.PspAdapter;
import com.payroute.psp.PspAdapterRegistry;
import com.payroute.psp.PspCircuitBreakers;
import com.payroute.psp.PspResult;
import com.payroute.routing.PaymentRouter;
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
import java.util.Optional;
import java.util.UUID;

@Service
public class ConfirmPaymentService {

    private static final Logger log = LoggerFactory.getLogger(ConfirmPaymentService.class);

    private final PaymentIntentRepository intentRepository;
    private final PaymentAttemptRepository attemptRepository;
    private final StateTransitionRepository transitionRepository;
    private final PaymentRouter router;
    private final PspAdapterRegistry adapterRegistry;
    private final PspCircuitBreakers circuitBreakers;
    private final PaymentStateMachine stateMachine;
    private final ConfirmFlowHooks hooks;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @PersistenceContext
    private EntityManager entityManager;

    public ConfirmPaymentService(PaymentIntentRepository intentRepository,
                                PaymentAttemptRepository attemptRepository,
                                StateTransitionRepository transitionRepository,
                                PaymentRouter router,
                                PspAdapterRegistry adapterRegistry,
                                PspCircuitBreakers circuitBreakers,
                                PaymentStateMachine stateMachine,
                                ConfirmFlowHooks hooks,
                                JdbcTemplate jdbcTemplate,
                                PlatformTransactionManager transactionManager,
                                Clock clock) {
        this.intentRepository = intentRepository;
        this.attemptRepository = attemptRepository;
        this.transitionRepository = transitionRepository;
        this.router = router;
        this.adapterRegistry = adapterRegistry;
        this.circuitBreakers = circuitBreakers;
        this.stateMachine = stateMachine;
        this.hooks = hooks;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public ConfirmIntentResult confirm(UUID intentId, UUID merchantId) {
        PrepareDecision decision = transactionTemplate.execute(status -> prepare(intentId, merchantId));
        if (decision.response() != null) {
            return decision.response();
        }

        PreparedAttempt attempt = decision.attempt();
        while (true) {
            PreparedAttempt current = attempt;
            hooks.afterAttemptRecorded(current.intentId(), current.attemptId());
            log.info("PSP call started intentId={} attemptId={} psp={}",
                    current.intentId(), current.attemptId(), current.psp());
            PspResult result = circuitBreakers.authorize(
                    current.psp(),
                    () -> current.adapter().authorise(current.request(), current.idempotencyKey())
            ).result();
            log.info("PSP result classified intentId={} attemptId={} outcome={}",
                    current.intentId(), current.attemptId(), result.getClass().getSimpleName());

            hooks.beforeSettlement();
            SettlementDecision settled = transactionTemplate.execute(status -> complete(current, result));
            if (settled.nextAttempt() == null) {
                return settled.response();
            }
            attempt = settled.nextAttempt();
        }
    }

    private PrepareDecision prepare(UUID intentId, UUID merchantId) {
        PaymentIntentEntity intent = intentRepository.findByIdAndMerchantId(intentId, merchantId)
                .orElseThrow(() -> new ResourceNotFoundException("intent_not_found", "Payment intent not found"));

        if (intent.getState() != PaymentState.CREATED) {
            return PrepareDecision.response(currentResponse(intent));
        }

        List<String> pspOrder = router.routeCandidates(intent);
        if (pspOrder.isEmpty()) {
            log.info("No route matched intentId={}", intentId);
            return PrepareDecision.response(failNoRoute(intent, PaymentTransitionConstants.CAUSE_NO_ROUTE));
        }

        String psp = pspOrder.getFirst();
        Optional<PspAdapter> adapter = adapterRegistry.find(psp);
        if (adapter.isEmpty()) {
            log.error("Routing rule selected an unregistered PSP intentId={} psp={}", intentId, psp);
            return PrepareDecision.response(failNoRoute(intent, PaymentTransitionConstants.CAUSE_NO_ROUTE));
        }

        stateMachine.assertTransition(PaymentState.CREATED, PaymentState.ROUTED);
        stateMachine.assertTransition(PaymentState.ROUTED, PaymentState.AUTH_PENDING);

        Instant now = clock.instant();
        UUID attemptId = UUID.randomUUID();
        int attemptNo = 1;
        String idempotencyKey = "payroute-" + intentId + "-auth-" + attemptNo;
        AuthRequest request = new AuthRequest(intentId.toString(), intent.getAmountMinor(), intent.getCurrency());
        long expectedVersion = intent.getVersion() + 1;

        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = 'AUTH_PENDING', version = version + 1, updated_at = ?
                WHERE id = ? AND state = 'CREATED' AND version = ?
                """,
                Timestamp.from(now),
                intentId,
                intent.getVersion()
        );
        if (updated == 0) {
            return PrepareDecision.response(reloadCurrentResponse(intentId, merchantId));
        }

        PaymentAttemptEntity attempt = new PaymentAttemptEntity(
                attemptId,
                intentId,
                attemptNo,
                psp,
                idempotencyKey,
                "AUTH",
                "PENDING",
                request.requestHash(),
                now
        );
        attemptRepository.saveAndFlush(attempt);

        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(), intentId, PaymentState.CREATED, PaymentState.ROUTED,
                PaymentTransitionConstants.CAUSE_ROUTE_SELECTED_PREFIX + psp,
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW,
                now
        ));
        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(), intentId, PaymentState.ROUTED, PaymentState.AUTH_PENDING,
                PaymentTransitionConstants.CAUSE_AUTHORIZATION_STARTED,
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW,
                now
        ));

        log.info("Routed intentId={} attemptId={} psp={}", intentId, attemptId, psp);
        log.info("Attempt recorded intentId={} attemptId={} attemptNo={} requestHash={}",
                intentId, attemptId, attemptNo, request.requestHash());
        return PrepareDecision.call(new PreparedAttempt(
                intentId,
                attemptId,
                merchantId,
                attemptNo,
                psp,
                idempotencyKey,
                expectedVersion,
                request,
                adapter.get(),
                pspOrder
        ));
    }

    private ConfirmIntentResult failNoRoute(PaymentIntentEntity intent, String failureCode) {
        stateMachine.assertTransition(PaymentState.CREATED, PaymentState.FAILED, failureCode);
        Instant now = clock.instant();
        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = 'FAILED', failure_code = ?, version = version + 1, updated_at = ?
                WHERE id = ? AND state = 'CREATED' AND version = ?
                """,
                failureCode,
                Timestamp.from(now),
                intent.getId(),
                intent.getVersion()
        );
        if (updated == 0) {
            return reloadCurrentResponse(intent.getId(), intent.getMerchantId());
        }
        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(), intent.getId(), PaymentState.CREATED, PaymentState.FAILED,
                failureCode, PaymentTransitionConstants.ACTOR_CONFIRM_FLOW, now
        ));
        entityManager.clear();
        PaymentIntentEntity failed = loadIntent(intent.getId(), intent.getMerchantId());
        return new ConfirmIntentResult(200, view(failed));
    }

    private SettlementDecision complete(PreparedAttempt attempt, PspResult result) {
        if (result instanceof PspResult.RejectedBeforeSend rejected) {
            return rejectOrFailover(attempt, rejected.reason());
        }
        Completion completion = completionFor(result);
        stateMachine.assertTransition(PaymentState.AUTH_PENDING, completion.intentState());
        Instant finishedAt = clock.instant();

        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = ?, failure_code = ?, version = version + 1, updated_at = ?
                WHERE id = ? AND version = ? AND state = 'AUTH_PENDING'
                """,
                completion.intentState().name(),
                completion.failureCode(),
                Timestamp.from(finishedAt),
                attempt.intentId(),
                attempt.expectedVersion()
        );
        if (updated == 0) {
            entityManager.clear();
            PaymentIntentEntity current = loadIntent(attempt.intentId(), attempt.merchantId());
            if (current.getState() == completion.intentState()) {
                log.info("Confirm settlement lost race to matching state intentId={} attemptId={} state={}",
                        attempt.intentId(), attempt.attemptId(), current.getState());
                return SettlementDecision.response(currentResponse(current));
            }
            log.error("Confirm result was not committed because intent changed intentId={} attemptId={}",
                    attempt.intentId(), attempt.attemptId());
            return SettlementDecision.response(currentResponse(current));
        }

        int attemptUpdated = jdbcTemplate.update(
                """
                UPDATE payment_attempt
                SET state = ?, psp_ref = ?, error_code = ?, outcome = ?, finished_at = ?
                WHERE id = ? AND state = 'PENDING'
                """,
                completion.attemptState(),
                completion.pspRef(),
                completion.errorCode(),
                completion.outcome(),
                Timestamp.from(finishedAt),
                attempt.attemptId()
        );
        if (attemptUpdated != 1) {
            throw new IllegalStateException("Pending authorization attempt disappeared: " + attempt.attemptId());
        }

        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(),
                attempt.intentId(),
                PaymentState.AUTH_PENDING,
                completion.intentState(),
                completion.transitionCause(),
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW,
                finishedAt
        ));
        entityManager.clear();
        PaymentIntentEntity settled = loadIntent(attempt.intentId(), attempt.merchantId());
        log.info("Confirm transaction 2 committed intentId={} attemptId={} state={}",
                attempt.intentId(), attempt.attemptId(), settled.getState());
        return SettlementDecision.response(new ConfirmIntentResult(statusFor(settled.getState()), view(settled)));
    }

    private SettlementDecision rejectOrFailover(PreparedAttempt attempt, String reason) {
        Instant finishedAt = clock.instant();
        int attemptUpdated = jdbcTemplate.update(
                """
                UPDATE payment_attempt
                SET state = 'REJECTED', error_code = ?, outcome = 'rejected_before_send', finished_at = ?
                WHERE id = ? AND state = 'PENDING'
                """,
                reason,
                Timestamp.from(finishedAt),
                attempt.attemptId()
        );
        if (attemptUpdated != 1) {
            throw new IllegalStateException("Pending authorization attempt disappeared: " + attempt.attemptId());
        }

        int nextIndex = attempt.pspOrder().indexOf(attempt.psp()) + 1;
        if (nextIndex < attempt.pspOrder().size()) {
            String nextPsp = attempt.pspOrder().get(nextIndex);
            PspAdapter nextAdapter = adapterRegistry.find(nextPsp)
                    .orElseThrow(() -> new IllegalStateException(
                            "Routing rule selected an unregistered PSP adapter: " + nextPsp
                    ));
            int nextAttemptNo = attempt.attemptNo() + 1;
            String idempotencyKey = "payroute-" + attempt.intentId() + "-auth-" + nextAttemptNo;
            Instant startedAt = clock.instant();
            UUID nextAttemptId = UUID.randomUUID();
            attemptRepository.saveAndFlush(new PaymentAttemptEntity(
                    nextAttemptId,
                    attempt.intentId(),
                    nextAttemptNo,
                    nextPsp,
                    idempotencyKey,
                    "AUTH",
                    "PENDING",
                    attempt.request().requestHash(),
                    startedAt
            ));
            circuitBreakers.recordFailover();
            log.info("Authorization failover intentId={} fromPsp={} toPsp={} attemptNo={}",
                    attempt.intentId(), attempt.psp(), nextPsp, nextAttemptNo);
            return SettlementDecision.next(new PreparedAttempt(
                    attempt.intentId(),
                    nextAttemptId,
                    attempt.merchantId(),
                    nextAttemptNo,
                    nextPsp,
                    idempotencyKey,
                    attempt.expectedVersion(),
                    attempt.request(),
                    nextAdapter,
                    attempt.pspOrder()
            ));
        }

        stateMachine.assertTransition(
                PaymentState.AUTH_PENDING,
                PaymentState.FAILED,
                PaymentTransitionConstants.CAUSE_PSP_UNAVAILABLE,
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW
        );
        int updated = jdbcTemplate.update(
                """
                UPDATE payment_intent
                SET state = 'FAILED', failure_code = ?, version = version + 1, updated_at = ?
                WHERE id = ? AND state = 'AUTH_PENDING' AND version = ?
                """,
                reason,
                Timestamp.from(finishedAt),
                attempt.intentId(),
                attempt.expectedVersion()
        );
        if (updated != 1) {
            entityManager.clear();
            return SettlementDecision.response(currentResponse(loadIntent(
                    attempt.intentId(), attempt.merchantId()
            )));
        }
        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(),
                attempt.intentId(),
                PaymentState.AUTH_PENDING,
                PaymentState.FAILED,
                PaymentTransitionConstants.CAUSE_PSP_UNAVAILABLE,
                PaymentTransitionConstants.ACTOR_CONFIRM_FLOW,
                finishedAt
        ));
        entityManager.clear();
        return SettlementDecision.response(new ConfirmIntentResult(
                200,
                view(loadIntent(attempt.intentId(), attempt.merchantId()))
        ));
    }

    private ConfirmIntentResult reloadCurrentResponse(UUID intentId, UUID merchantId) {
        entityManager.clear();
        return currentResponse(loadIntent(intentId, merchantId));
    }

    private PaymentIntentEntity loadIntent(UUID intentId, UUID merchantId) {
        return intentRepository.findByIdAndMerchantId(intentId, merchantId)
                .orElseThrow(() -> new ResourceNotFoundException("intent_not_found", "Payment intent not found"));
    }

    private ConfirmIntentResult currentResponse(PaymentIntentEntity intent) {
        PaymentState state = intent.getState();
        if (state == PaymentState.AUTHORISED || state == PaymentState.FAILED || state == PaymentState.UNKNOWN) {
            return new ConfirmIntentResult(statusFor(state), view(intent));
        }
        if (state == PaymentState.ROUTED || state == PaymentState.AUTH_PENDING) {
            throw new ConflictException(
                    "confirm_in_progress",
                    "A confirmation is already in progress; retrieve the payment intent state"
            );
        }
        throw new ConflictException("invalid_state", "Payment intent cannot be confirmed from state " + state);
    }

    private int statusFor(PaymentState state) {
        return state == PaymentState.UNKNOWN ? 202 : 200;
    }

    private PaymentIntentView view(PaymentIntentEntity intent) {
        List<StateTransitionEntity> transitions =
                transitionRepository.findByIntentIdOrderByAtAscIdAsc(intent.getId());
        List<PaymentAttemptEntity> attempts =
                attemptRepository.findByIntentIdOrderByStartedAtAsc(intent.getId());
        return IntentModels.PaymentIntentView.from(intent, transitions, attempts);
    }

    private Completion completionFor(PspResult result) {
        if (result instanceof PspResult.Approved approved) {
            return new Completion(PaymentState.AUTHORISED, "SUCCEEDED", approved.pspRef(),
                    null, "approved", null, PaymentTransitionConstants.CAUSE_AUTHORIZATION_APPROVED);
        }
        if (result instanceof PspResult.Declined declined) {
            return new Completion(PaymentState.FAILED, "DECLINED", null,
                    declined.code(), "declined", declined.code(),
                    PaymentTransitionConstants.CAUSE_AUTHORIZATION_DECLINED);
        }
        if (result instanceof PspResult.RejectedBeforeSend rejected) {
            return new Completion(PaymentState.FAILED, "REJECTED", null,
                    rejected.reason(), "rejected_before_send", rejected.reason(),
                    PaymentTransitionConstants.CAUSE_AUTHORIZATION_REJECTED_BEFORE_SEND);
        }
        PspResult.Unknown unknown = (PspResult.Unknown) result;
        return new Completion(PaymentState.UNKNOWN, "UNKNOWN", null,
                unknown.reason(), "unknown", null, PaymentTransitionConstants.CAUSE_AUTHORIZATION_UNKNOWN);
    }

    private record PrepareDecision(PreparedAttempt attempt, ConfirmIntentResult response) {
        static PrepareDecision call(PreparedAttempt attempt) {
            return new PrepareDecision(attempt, null);
        }

        static PrepareDecision response(ConfirmIntentResult response) {
            return new PrepareDecision(null, response);
        }
    }

    private record PreparedAttempt(
            UUID intentId,
            UUID attemptId,
            UUID merchantId,
            int attemptNo,
            String psp,
            String idempotencyKey,
            long expectedVersion,
            AuthRequest request,
            PspAdapter adapter,
            List<String> pspOrder
    ) {
    }

    private record SettlementDecision(PreparedAttempt nextAttempt, ConfirmIntentResult response) {
        static SettlementDecision next(PreparedAttempt attempt) {
            return new SettlementDecision(attempt, null);
        }

        static SettlementDecision response(ConfirmIntentResult response) {
            return new SettlementDecision(null, response);
        }
    }

    private record Completion(
            PaymentState intentState,
            String attemptState,
            String pspRef,
            String errorCode,
            String outcome,
            String failureCode,
            String transitionCause
    ) {
    }
}
