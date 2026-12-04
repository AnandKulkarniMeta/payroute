package com.payroute;

import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.MerchantStatus;
import com.payroute.intent.PaymentAttemptEntity;
import com.payroute.intent.PaymentAttemptRepository;
import com.payroute.intent.PaymentIntentEntity;
import com.payroute.intent.PaymentIntentRepository;
import com.payroute.intent.PaymentIntentService;
import com.payroute.intent.PaymentState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentIntentIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private PaymentIntentRepository intentRepository;

    @Autowired
    private PaymentAttemptRepository attemptRepository;

    @Autowired
    private PaymentIntentService paymentIntentService;

    @Test
    void createAndGetIntentReturnsStateAndOrderedHistory() {
        String apiKey = "key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Acme Store", apiKey, MerchantStatus.ACTIVE);

        ResponseEntity<PaymentIntentView> created = postCreate(
                apiKey,
                "idem-create-1",
                """
                {"amountMinor": 25000, "currency": "inr", "paymentMethod": "upi", "bankCode": "hdfc"}
                """
        );

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody()).isNotNull();
        PaymentIntentView body = created.getBody();
        assertThat(body.merchantId()).isEqualTo(merchantId);
        assertThat(body.amountMinor()).isEqualTo(25000L);
        assertThat(body.currency()).isEqualTo("INR");
        assertThat(body.paymentMethod()).isEqualTo("UPI");
        assertThat(body.bankCode()).isEqualTo("HDFC");
        assertThat(body.state()).isEqualTo(PaymentState.CREATED);
        assertThat(body.version()).isZero();
        assertThat(body.transitions()).hasSize(1);
        assertThat(body.transitions().getFirst().fromState()).isNull();
        assertThat(body.transitions().getFirst().toState()).isEqualTo(PaymentState.CREATED);

        HttpHeaders getHeaders = new HttpHeaders();
        getHeaders.set("X-API-Key", apiKey);
        ResponseEntity<PaymentIntentView> fetched = restTemplate.exchange(
                "/v1/payment-intents/" + body.id(),
                HttpMethod.GET,
                new HttpEntity<>(getHeaders),
                PaymentIntentView.class
        );
        assertThat(fetched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fetched.getBody()).isNotNull();
        assertThat(fetched.getBody().id()).isEqualTo(body.id());
        assertThat(fetched.getBody().transitions()).hasSize(1);
    }

    @Test
    void idempotentReplayReturnsStoredResponseAndMismatchReturns422() {
        String apiKey = "key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Replay Store", apiKey, MerchantStatus.ACTIVE);
        String idemKey = "idem-replay-" + UUID.randomUUID();

        ResponseEntity<PaymentIntentView> first = postCreate(
                apiKey,
                idemKey,
                """
                {"amountMinor": 10000, "currency": "INR", "paymentMethod": "CARD", "bankCode": "ICICI"}
                """
        );
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID intentId = first.getBody().id();

        // Replay with identical values in a different JSON field order
        ResponseEntity<PaymentIntentView> replay = postCreate(
                apiKey,
                idemKey,
                """
                {"bankCode": "ICICI", "paymentMethod": "CARD", "currency": "INR", "amountMinor": 10000}
                """
        );
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isNotNull();
        assertThat(replay.getBody().id()).isEqualTo(intentId);

        Integer rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_intent WHERE merchant_id = ? AND idempotency_key = ?",
                Integer.class,
                merchantId,
                idemKey
        );
        assertThat(rowCount).isEqualTo(1);

        // Reuse same Idempotency-Key with a different amount -> 422 problem+json
        ResponseEntity<Map> mismatch = postCreateRaw(
                apiKey,
                idemKey,
                """
                {"amountMinor": 99999, "currency": "INR", "paymentMethod": "CARD", "bankCode": "ICICI"}
                """
        );
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(mismatch.getHeaders().getContentType()).isNotNull();
        assertThat(mismatch.getHeaders().getContentType().toString()).contains("application/problem+json");
        assertThat(mismatch.getBody()).containsEntry("errorCode", "idempotency_key_reused_with_different_payload");
    }

    @Test
    void missingIdempotencyKeyReturns400ProblemJson() {
        String apiKey = "key-" + UUID.randomUUID();
        seedMerchant("Header Check Store", apiKey, MerchantStatus.ACTIVE);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);

        ResponseEntity<Map> resp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>("""
                        {"amountMinor": 5000, "currency": "INR", "paymentMethod": "UPI"}
                        """, headers),
                Map.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getHeaders().getContentType().toString()).contains("application/problem+json");
        assertThat(resp.getBody()).containsEntry("errorCode", "missing_idempotency_key");
    }

    @Test
    void concurrentDuplicateCreatesProduceSingleIntentAndConsistentResponses() throws Exception {
        String apiKey = "key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Concurrent Store", apiKey, MerchantStatus.ACTIVE);
        String idemKey = "idem-concurrent-" + UUID.randomUUID();
        String payload = """
                {"amountMinor": 45000, "currency": "INR", "paymentMethod": "CARD", "bankCode": "AXIS"}
                """;

        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<ResponseEntity<PaymentIntentView>>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postCreate(apiKey, idemKey, payload);
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        List<UUID> returnedIds = new ArrayList<>();
        for (Future<ResponseEntity<PaymentIntentView>> f : futures) {
            ResponseEntity<PaymentIntentView> r = f.get(15, TimeUnit.SECONDS);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(r.getBody()).isNotNull();
            returnedIds.add(r.getBody().id());
        }
        pool.shutdownNow();

        assertThat(returnedIds).hasSize(threads);
        assertThat(returnedIds.stream().distinct().count()).isEqualTo(1);

        Integer dbCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_intent WHERE merchant_id = ? AND idempotency_key = ?",
                Integer.class,
                merchantId,
                idemKey
        );
        assertThat(dbCount).isEqualTo(1);
    }

    @Test
    void optimisticConcurrencyDetectsStaleVersionUpdate() {
        String apiKey = "key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Optimistic Store", apiKey, MerchantStatus.ACTIVE);

        ResponseEntity<PaymentIntentView> created = postCreate(
                apiKey,
                "idem-opt-" + UUID.randomUUID(),
                """
                {"amountMinor": 12000, "currency": "INR", "paymentMethod": "UPI"}
                """
        );
        UUID intentId = created.getBody().id();

        // Load two independent detached snapshots at version 0
        PaymentIntentEntity staleSnapshot = intentRepository.findById(intentId).orElseThrow();
        assertThat(staleSnapshot.getVersion()).isZero();

        // Advance state in DB (version 0 -> 1)
        PaymentIntentEntity updated = paymentIntentService.transitionState(
                intentId, PaymentState.ROUTED, "ROUTER_SELECTED", "system"
        );
        assertThat(updated.getVersion()).isEqualTo(1L);
        assertThat(updated.getState()).isEqualTo(PaymentState.ROUTED);

        // Attempting to persist the stale version 0 snapshot must fail with optimistic locking error
        assertThatThrownBy(() -> intentRepository.saveAndFlush(staleSnapshot))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    void databaseEnforcesSingleCapturedAttemptAndAppendOnlyTransitionsAndRefundBounds() {
        String apiKey = "key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("DB Invariant Store", apiKey, MerchantStatus.ACTIVE);
        UUID intentId = postCreate(
                apiKey,
                "idem-db-" + UUID.randomUUID(),
                """
                {"amountMinor": 10000, "currency": "INR", "paymentMethod": "CARD"}
                """
        ).getBody().id();

        Instant now = Instant.now();
        attemptRepository.saveAndFlush(new PaymentAttemptEntity(
                UUID.randomUUID(), intentId, 1, "simpsp", "psp-key-1-" + UUID.randomUUID(),
                "CAPTURE", "CAPTURED", "hash-1", now
        ));

        // Partial unique index must reject a second CAPTURED attempt on the same intent
        assertThatThrownBy(() -> attemptRepository.saveAndFlush(new PaymentAttemptEntity(
                UUID.randomUUID(), intentId, 2, "simpsp", "psp-key-2-" + UUID.randomUUID(),
                "CAPTURE", "CAPTURED", "hash-2", now
        ))).isInstanceOf(DataIntegrityViolationException.class);

        // Append-only trigger must block UPDATE and DELETE on state_transition
        assertThatThrownBy(() -> ownerJdbcTemplate.update(
                "UPDATE state_transition SET cause = 'TAMPERED' WHERE intent_id = ?", intentId
        )).isInstanceOf(DataAccessException.class);

        assertThatThrownBy(() -> ownerJdbcTemplate.update(
                "DELETE FROM state_transition WHERE intent_id = ?", intentId
        )).isInstanceOf(DataAccessException.class);

        // CHECK constraint must block refunded_amount_minor > 0 while not CAPTURED, or > amount_minor
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE payment_intent SET refunded_amount_minor = 500 WHERE id = ?", intentId
        )).isInstanceOf(DataAccessException.class);
    }

    private ResponseEntity<PaymentIntentView> postCreate(String apiKey, String idempotencyKey, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(jsonBody, headers),
                PaymentIntentView.class
        );
    }

    private ResponseEntity<Map> postCreateRaw(String apiKey, String idempotencyKey, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(jsonBody, headers),
                Map.class
        );
    }
}
