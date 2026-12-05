package com.payroute.intent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payroute.common.ResourceNotFoundException;
import com.payroute.intent.IntentModels.CreateIntentCommand;
import com.payroute.intent.IntentModels.CreateIntentResult;
import com.payroute.intent.IntentModels.PaymentIntentView;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Transactional persistence boundary for payment intents.
 * Separated from PaymentIntentService so unique-constraint races roll back cleanly
 * before reading the winning idempotency_record in a fresh transaction.
 */
@Service
public class PaymentIntentPersistenceService {

    private final PaymentIntentRepository intentRepository;
    private final StateTransitionRepository transitionRepository;
    private final IdempotencyRecordJdbcRepository idempotencyRepository;
    private final PaymentStateMachine stateMachine;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentIntentPersistenceService(PaymentIntentRepository intentRepository,
                                           StateTransitionRepository transitionRepository,
                                           IdempotencyRecordJdbcRepository idempotencyRepository,
                                           PaymentStateMachine stateMachine,
                                           ObjectMapper objectMapper,
                                           Clock clock) {
        this.intentRepository = intentRepository;
        this.transitionRepository = transitionRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.stateMachine = stateMachine;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public CreateIntentResult persistNewIntent(UUID merchantId,
                                               String endpoint,
                                               String idempotencyKey,
                                               String requestHash,
                                               CreateIntentCommand command,
                                               String actor) {
        Instant now = clock.instant();
        UUID intentId = UUID.randomUUID();

        PaymentIntentEntity intent = new PaymentIntentEntity(
                intentId,
                merchantId,
                idempotencyKey,
                requestHash,
                command.amountMinor(),
                command.currency(),
                command.paymentMethod(),
                command.bankCode(),
                PaymentState.CREATED,
                now
        );
        // Flush JPA insert before JdbcTemplate writes so FK constraints/reads see a consistent state.
        intent = intentRepository.saveAndFlush(intent);

        StateTransitionEntity initialTransition = new StateTransitionEntity(
                UUID.randomUUID(),
                intentId,
                null,
                PaymentState.CREATED,
                PaymentTransitionConstants.CAUSE_INTENT_CREATED,
                actor,
                now
        );
        transitionRepository.saveAndFlush(initialTransition);

        PaymentIntentView view = PaymentIntentView.from(intent, List.of(initialTransition), List.of());
        int status = HttpStatus.CREATED.value();
        idempotencyRepository.insert(
                merchantId,
                endpoint,
                idempotencyKey,
                requestHash,
                status,
                serialize(view)
        );
        return new CreateIntentResult(status, view);
    }

    @Transactional
    public PaymentIntentEntity transitionState(UUID intentId,
                                               PaymentState targetState,
                                               String cause,
                                               String actor) {
        PaymentIntentEntity intent = intentRepository.findById(intentId)
                .orElseThrow(() -> new ResourceNotFoundException("intent_not_found", "Payment intent not found"));

        PaymentState previous = intent.getState();
        stateMachine.assertTransition(previous, targetState, cause, actor);

        Instant now = clock.instant();
        intent.applyValidatedTransition(targetState, now);
        PaymentIntentEntity saved = intentRepository.saveAndFlush(intent);

        transitionRepository.saveAndFlush(new StateTransitionEntity(
                UUID.randomUUID(),
                intentId,
                previous,
                targetState,
                cause,
                actor,
                now
        ));
        return saved;
    }

    private String serialize(PaymentIntentView view) {
        try {
            return objectMapper.writeValueAsString(view);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize PaymentIntentView", ex);
        }
    }
}
