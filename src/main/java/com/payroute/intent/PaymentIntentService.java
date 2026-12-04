package com.payroute.intent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payroute.common.IdempotencyConflictException;
import com.payroute.common.OptimisticConflictException;
import com.payroute.common.RequestHasher;
import com.payroute.common.ResourceNotFoundException;
import com.payroute.intent.IdempotencyRecordJdbcRepository.StoredRecord;
import com.payroute.intent.IntentModels.CreateIntentCommand;
import com.payroute.intent.IntentModels.CreateIntentResult;
import com.payroute.intent.IntentModels.PaymentIntentView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentIntentService {

    public static final String CREATE_ENDPOINT = "POST /v1/payment-intents";
    private static final Logger log = LoggerFactory.getLogger(PaymentIntentService.class);

    private final PaymentIntentRepository intentRepository;
    private final PaymentAttemptRepository attemptRepository;
    private final StateTransitionRepository transitionRepository;
    private final IdempotencyRecordJdbcRepository idempotencyRepository;
    private final PaymentIntentPersistenceService persistenceService;
    private final RequestHasher requestHasher;
    private final ObjectMapper objectMapper;

    public PaymentIntentService(PaymentIntentRepository intentRepository,
                                PaymentAttemptRepository attemptRepository,
                                StateTransitionRepository transitionRepository,
                                IdempotencyRecordJdbcRepository idempotencyRepository,
                                PaymentIntentPersistenceService persistenceService,
                                RequestHasher requestHasher,
                                ObjectMapper objectMapper) {
        this.intentRepository = intentRepository;
        this.attemptRepository = attemptRepository;
        this.transitionRepository = transitionRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.persistenceService = persistenceService;
        this.requestHasher = requestHasher;
        this.objectMapper = objectMapper;
    }

    /**
     * Creates a payment intent idempotently. Intentionally non-transactional at the outer
     * boundary so concurrent duplicate inserts that hit PostgreSQL unique constraints can
     * cleanly read the committed winner in a subsequent read.
     */
    public CreateIntentResult createIntent(UUID merchantId,
                                           String idempotencyKey,
                                           CreateIntentCommand command,
                                           String actor) {
        String requestHash = requestHasher.hashObject(command);

        Optional<StoredRecord> existing = idempotencyRepository.find(merchantId, CREATE_ENDPOINT, idempotencyKey);
        if (existing.isPresent()) {
            return replayOrThrow(existing.get(), requestHash, merchantId);
        }

        try {
            CreateIntentResult created = persistenceService.persistNewIntent(
                    merchantId, CREATE_ENDPOINT, idempotencyKey, requestHash, command, actor
            );
            log.info("Created payment intent id={} merchantId={} state={}",
                    created.body().id(), merchantId, created.body().state());
            return created;
        } catch (DataIntegrityViolationException ex) {
            // Concurrent request won the unique constraint race; reload committed idempotency record.
            Optional<StoredRecord> winner = idempotencyRepository.find(merchantId, CREATE_ENDPOINT, idempotencyKey);
            if (winner.isPresent()) {
                return replayOrThrow(winner.get(), requestHash, merchantId);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public PaymentIntentView getIntent(UUID intentId, UUID scopedMerchantIdOrNull) {
        Optional<PaymentIntentEntity> intentOpt = (scopedMerchantIdOrNull != null)
                ? intentRepository.findByIdAndMerchantId(intentId, scopedMerchantIdOrNull)
                : intentRepository.findById(intentId);

        PaymentIntentEntity intent = intentOpt.orElseThrow(() ->
                new ResourceNotFoundException("intent_not_found", "Payment intent not found"));

        List<StateTransitionEntity> transitions = transitionRepository.findByIntentIdOrderByAtAscIdAsc(intentId);
        List<PaymentAttemptEntity> attempts = attemptRepository.findByIntentIdOrderByStartedAtAsc(intentId);
        return PaymentIntentView.from(intent, transitions, attempts);
    }

    public PaymentIntentEntity transitionState(UUID intentId, PaymentState targetState, String cause, String actor) {
        try {
            return persistenceService.transitionState(intentId, targetState, cause, actor);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw new OptimisticConflictException(
                    "Payment intent " + intentId + " was modified concurrently; reload and retry"
            );
        }
    }

    private CreateIntentResult replayOrThrow(StoredRecord record, String requestHash, UUID merchantId) {
        if (!record.requestHash().equals(requestHash)) {
            log.warn("Idempotency payload mismatch for merchantId={}", merchantId);
            throw new IdempotencyConflictException(
                    "Idempotency-Key was already used with a different request payload"
            );
        }
        return new CreateIntentResult(record.responseStatus(), deserialize(record.responseBodyJson()));
    }

    private PaymentIntentView deserialize(String json) {
        try {
            return objectMapper.readValue(json, PaymentIntentView.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize stored idempotency response", ex);
        }
    }
}
