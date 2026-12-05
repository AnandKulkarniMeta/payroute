package com.payroute;

import com.payroute.intent.MerchantStatus;
import com.payroute.webhook.WebhookEventPayload;
import com.payroute.webhook.WebhookProperties;
import com.payroute.webhook.WebhookProcessingHooks;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@Import(WebhookProcessingIntegrationTest.HooksConfiguration.class)
class WebhookProcessingIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final AtomicBoolean THROW_AFTER_EVENT_INSERT = new AtomicBoolean();
    private static final AtomicBoolean THROW_AFTER_LEDGER_POST = new AtomicBoolean();

    @Autowired
    private WebhookProperties webhookProperties;

    @Autowired
    private Clock clock;

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void resetWebhookHooks() {
        THROW_AFTER_EVENT_INSERT.set(false);
        THROW_AFTER_LEDGER_POST.set(false);
    }

    private record Delivery(byte[] body, String signature) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class HooksConfiguration {

        @Bean
        @Primary
        WebhookProcessingHooks throwingHooks() {
            return new WebhookProcessingHooks() {
                @Override
                public void afterEventInserted(WebhookEventPayload event) {
                    if (THROW_AFTER_EVENT_INSERT.get()) {
                        throw new IllegalStateException("simulated failure after webhook event insert");
                    }
                }

                @Override
                public void afterLedgerPosted(UUID intentId) {
                    if (THROW_AFTER_LEDGER_POST.get()) {
                        throw new IllegalStateException("simulated failure after webhook ledger post");
                    }
                }
            };
        }
    }

    @Test
    void signedAuthorizationWebhookAppliesOnceAndDuplicateIsAcknowledged() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        byte[] body = payload(fixture, "evt-auth-success", "authorization.approved",
                "auth-" + fixture.intentId(), null, null);
        String signature = signature(body);
        double appliedCountBefore = meterRegistry.counter("webhook_events_total", "outcome", "APPLIED").count();
        double duplicateCountBefore = meterRegistry.counter("webhook_events_total", "outcome", "DUPLICATE").count();

        ResponseEntity<Map> first = post("/v1/webhooks/simpsp", body, signature, MediaType.APPLICATION_JSON);
        ResponseEntity<Map> duplicate = post("/v1/webhooks/simpsp", body, signature, MediaType.APPLICATION_JSON);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody()).containsEntry("outcome", "APPLIED");
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getBody()).containsEntry("outcome", "DUPLICATE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("AUTHORISED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE id = ?",
                String.class,
                fixture.attemptId()
        )).isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT psp_ref FROM payment_attempt WHERE id = ?",
                String.class,
                fixture.attemptId()
        )).isEqualTo("auth-" + fixture.intentId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE psp = 'simpsp' AND event_id = ?",
                Long.class,
                "evt-auth-success"
        )).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT actor FROM state_transition WHERE intent_id = ? AND to_state = 'AUTHORISED'",
                String.class,
                fixture.intentId()
        )).isEqualTo("webhook");
        assertThat(meterRegistry.counter("webhook_events_total", "outcome", "APPLIED").count())
                .isEqualTo(appliedCountBefore + 1);
        assertThat(meterRegistry.counter("webhook_events_total", "outcome", "DUPLICATE").count())
                .isEqualTo(duplicateCountBefore + 1);
    }

    @Test
    void captureWebhookMovesUnknownIntentAndPostsOneBalancedLedgerEntry() throws Exception {
        Fixture fixture = unknownCaptureAttempt();
        String authorizationId = "auth-" + fixture.intentId();
        byte[] body = payload(
                fixture,
                "evt-capture-success",
                "capture.captured",
                authorizationId,
                "capture-" + fixture.intentId(),
                null
        );
        String signature = signature(body);

        ResponseEntity<Map> first = post("/v1/webhooks/simpsp", body, signature, MediaType.APPLICATION_JSON);
        ResponseEntity<Map> duplicate = post("/v1/webhooks/simpsp", body, signature, MediaType.APPLICATION_JSON);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody()).containsEntry("outcome", "APPLIED");
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getBody()).containsEntry("outcome", "DUPLICATE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("CAPTURED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT captured_attempt_id FROM payment_intent WHERE id = ?",
                UUID.class,
                fixture.intentId()
        )).isEqualTo(fixture.attemptId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE id = ?",
                String.class,
                fixture.attemptId()
        )).isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND idempotency_key = ?",
                Long.class,
                fixture.intentId(),
                "capture:" + fixture.intentId()
        )).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT SUM(posting.debit_minor)
                FROM posting JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.intent_id = ?
                """,
                Long.class,
                fixture.intentId()
        )).isEqualTo(1500L);
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT SUM(posting.credit_minor)
                FROM posting JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.intent_id = ?
                """,
                Long.class,
                fixture.intentId()
        )).isEqualTo(1500L);
    }

    @Test
    void authorizationDeclineResolvesUnknownIntentToFailed() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        byte[] body = payload(
                fixture,
                "evt-auth-declined",
                "authorization.declined",
                "auth-" + fixture.intentId(),
                null,
                "do_not_honour"
        );

        ResponseEntity<Map> response = post(
                "/v1/webhooks/simpsp", body, signature(body), MediaType.APPLICATION_JSON
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("outcome", "APPLIED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("FAILED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT failure_code FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("do_not_honour");
    }

    @Test
    void captureDeclineReturnsUnknownIntentToAuthorisedWithoutLedgerPosting() throws Exception {
        Fixture fixture = unknownCaptureAttempt();
        byte[] body = payload(
                fixture,
                "evt-capture-declined",
                "capture.declined",
                "auth-" + fixture.intentId(),
                null,
                "do_not_honour"
        );

        ResponseEntity<Map> response = post(
                "/v1/webhooks/simpsp", body, signature(body), MediaType.APPLICATION_JSON
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("outcome", "APPLIED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("AUTHORISED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE id = ?",
                String.class,
                fixture.attemptId()
        )).isEqualTo("DECLINED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                fixture.intentId()
        )).isZero();
    }

    @Test
    void invalidSignatureAndMalformedSignedJsonAreNeverStored() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        long eventCountBefore = jdbcTemplate.queryForObject("SELECT count(*) FROM psp_webhook_event", Long.class);
        byte[] validBody = payload(fixture, "evt-invalid-signature", "authorization.approved",
                "auth-" + fixture.intentId(), null, null);
        byte[] tamperedBody = validBody.clone();
        tamperedBody[tamperedBody.length - 2] ^= 1;

        ResponseEntity<Map> invalidSignature = post(
                "/v1/webhooks/simpsp", tamperedBody, signature(validBody), MediaType.APPLICATION_JSON
        );
        assertThat(invalidSignature.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(
                "/v1/webhooks/simpsp",
                validBody,
                signature(validBody, "wrong-secret-with-at-least-thirty-two-characters", clock.instant()),
                MediaType.APPLICATION_JSON
        ).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(
                "/v1/webhooks/simpsp",
                validBody,
                signature(validBody, webhookProperties.getSecrets().getFirst(), clock.instant().minusSeconds(6)),
                MediaType.APPLICATION_JSON
        ).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(
                "/v1/webhooks/simpsp",
                validBody,
                signature(validBody, webhookProperties.getSecrets().getFirst(), clock.instant().plusSeconds(6)),
                MediaType.APPLICATION_JSON
        ).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(
                "/v1/webhooks/simpsp", validBody, null, MediaType.APPLICATION_JSON
        ).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-invalid-signature"
        )).isZero();

        byte[] malformed = "{}".getBytes(StandardCharsets.UTF_8);
        ResponseEntity<Map> malformedResponse = post(
                "/v1/webhooks/simpsp", malformed, signature(malformed), MediaType.APPLICATION_JSON
        );
        assertThat(malformedResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event",
                Long.class
        )).isEqualTo(eventCountBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("UNKNOWN");
        assertThat(meterRegistry.counter("webhook_rejected_total", "reason", "signature").count())
                .isGreaterThanOrEqualTo(5.0);
    }

    @Test
    void endpointEnforcesSizeContentTypeAndExactPublicRoute() throws Exception {
        long eventCountBefore = jdbcTemplate.queryForObject("SELECT count(*) FROM psp_webhook_event", Long.class);
        ResponseEntity<Map> unknownPsp = post(
                "/v1/webhooks/unknown", "{}".getBytes(StandardCharsets.UTF_8), null, MediaType.APPLICATION_JSON
        );
        assertThat(unknownPsp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> missingSignature = post(
                "/v1/webhooks/simpsp", "{}".getBytes(StandardCharsets.UTF_8), null, MediaType.APPLICATION_JSON
        );
        assertThat(missingSignature.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM psp_webhook_event", Long.class))
                .isEqualTo(eventCountBefore);

        ResponseEntity<Map> wrongContentType = post(
                "/v1/webhooks/simpsp", "{}".getBytes(StandardCharsets.UTF_8), null, MediaType.TEXT_PLAIN
        );
        assertThat(wrongContentType.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);

        ResponseEntity<Map> oversized = post(
                "/v1/webhooks/simpsp", new byte[65_537], null, MediaType.APPLICATION_JSON
        );
        assertThat(oversized.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);

        ResponseEntity<Map> lookalike = restTemplate.exchange(
                "/v1/webhooks/simpsp/extra",
                HttpMethod.POST,
                new HttpEntity<>("{}", jsonHeaders()),
                Map.class
        );
        assertThat(lookalike.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<Map> otherEndpoint = restTemplate.getForEntity("/v1/payment-intents", Map.class);
        assertThat(otherEndpoint.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<Map> getWebhook = restTemplate.getForEntity("/v1/webhooks/simpsp", Map.class);
        assertThat(getWebhook.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void thirtyConcurrentDeliveriesStoreAndApplyCaptureOnlyOnce() throws Exception {
        Fixture fixture = unknownCaptureAttempt();
        byte[] body = payload(
                fixture,
                "evt-concurrent-capture-" + fixture.intentId(),
                "capture.captured",
                "auth-" + fixture.intentId(),
                "capture-" + fixture.intentId(),
                null
        );
        List<ResponseEntity<Map>> responses = postConcurrently(body, signature(body), 30);

        assertThat(responses).hasSize(30).allSatisfy(response ->
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK));
        assertThat(responses).filteredOn(response -> "APPLIED".equals(response.getBody().get("outcome")))
                .hasSize(1);
        assertThat(responses).filteredOn(response -> "DUPLICATE".equals(response.getBody().get("outcome")))
                .hasSize(29);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-concurrent-capture-" + fixture.intentId()
        )).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT coalesce(sum(posting.debit_minor), 0) - coalesce(sum(posting.credit_minor), 0)
                FROM posting JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.intent_id = ?
                """,
                Long.class,
                fixture.intentId()
        )).isZero();
    }

    @Test
    void capturePendingAndCapturedEventsRemainSafeAcrossDeliveryOrdersAndDuplicates() throws Exception {
        List<List<String>> schedules = List.of(
                List.of("pending", "pending", "captured", "captured"),
                List.of("captured", "captured", "pending", "pending"),
                List.of("pending", "captured", "pending", "captured"),
                List.of("captured", "pending", "captured", "pending")
        );

        for (List<String> schedule : schedules) {
            Fixture fixture = unknownCaptureAttempt();
            for (String step : schedule) {
                boolean pending = "pending".equals(step);
                String eventId = "evt-order-" + fixture.intentId() + "-" + step;
                byte[] body = payload(
                        fixture,
                        eventId,
                        pending ? "capture.pending" : "capture.captured",
                        "auth-" + fixture.intentId(),
                        pending ? null : "capture-" + fixture.intentId(),
                        null
                );
                ResponseEntity<Map> response = post(
                        "/v1/webhooks/simpsp", body, signature(body), MediaType.APPLICATION_JSON
                );
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            }

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ?",
                    String.class,
                    fixture.intentId()
            )).isEqualTo("CAPTURED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM psp_webhook_event WHERE intent_id = ?",
                    Long.class,
                    fixture.intentId()
            )).isEqualTo(2L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                    Long.class,
                    fixture.intentId()
            )).isEqualTo(1L);
        }
    }

    @Test
    void pendingApprovedAndDuplicateApprovalMayRaceWithoutInconsistentState() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        byte[] pending = payload(
                fixture, "evt-racing-pending-" + fixture.intentId(), "authorization.pending",
                "auth-" + fixture.intentId(), null, null
        );
        byte[] approved = payload(
                fixture, "evt-racing-approved-" + fixture.intentId(), "authorization.approved",
                "auth-" + fixture.intentId(), null, null
        );
        List<Delivery> deliveries = List.of(
                new Delivery(pending, signature(pending)),
                new Delivery(approved, signature(approved)),
                new Delivery(approved, signature(approved))
        );
        List<ResponseEntity<Map>> responses = postConcurrently(deliveries);

        assertThat(responses).hasSize(3).allSatisfy(response ->
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("AUTHORISED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE intent_id = ?",
                Long.class,
                fixture.intentId()
        )).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM state_transition WHERE intent_id = ? AND to_state = 'AUTHORISED' AND actor = 'webhook'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1L);
    }

    @Test
    void unmatchedWebhookIsStoredWithoutChangingPaymentState() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        byte[] body = payload(
                fixture,
                "evt-unmatched-" + fixture.intentId(),
                "authorization.approved",
                "auth-" + fixture.intentId(),
                null,
                null
        );
        body = new String(body, StandardCharsets.UTF_8)
                .replace(fixture.idempotencyKey(), "unknown-idempotency-key")
                .getBytes(StandardCharsets.UTF_8);

        ResponseEntity<Map> response = post(
                "/v1/webhooks/simpsp", body, signature(body), MediaType.APPLICATION_JSON
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("outcome", "UNMATCHED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT processing_outcome FROM psp_webhook_event WHERE event_id = ?",
                String.class,
                "evt-unmatched-" + fixture.intentId()
        )).isEqualTo("UNMATCHED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                fixture.intentId()
        )).isEqualTo("UNKNOWN");
    }

    @Test
    void rejectedEventsCannotPoisonTheEventIdBeforeTheValidDelivery() throws Exception {
        Fixture fixture = unknownAuthorizationAttempt();
        byte[] validBody = payload(
                fixture, "evt-poisoning-" + fixture.intentId(), "authorization.approved",
                "auth-" + fixture.intentId(), null, null
        );
        byte[] changedBody = validBody.clone();
        changedBody[changedBody.length - 2] ^= 1;

        ResponseEntity<Map> invalid = post(
                "/v1/webhooks/simpsp", changedBody, signature(validBody), MediaType.APPLICATION_JSON
        );
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-poisoning-" + fixture.intentId()
        )).isZero();

        ResponseEntity<Map> valid = post(
                "/v1/webhooks/simpsp", validBody, signature(validBody), MediaType.APPLICATION_JSON
        );
        assertThat(valid.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(valid.getBody()).containsEntry("outcome", "APPLIED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-poisoning-" + fixture.intentId()
        )).isEqualTo(1L);
    }

    @Test
    void previousSecretIsAcceptedOnlyWhileConfigured() throws Exception {
        List<String> currentSecrets = new ArrayList<>(webhookProperties.getSecrets());
        String previousSecret = "previous-webhook-secret-configured-for-rotation";
        try {
            webhookProperties.setSecrets(List.of(currentSecrets.getFirst(), previousSecret));
            Fixture acceptedFixture = unknownAuthorizationAttempt();
            byte[] acceptedBody = payload(
                    acceptedFixture,
                    "evt-rotation-accepted-" + acceptedFixture.intentId(),
                    "authorization.approved",
                    "auth-" + acceptedFixture.intentId(),
                    null,
                    null
            );
            ResponseEntity<Map> accepted = post(
                    "/v1/webhooks/simpsp",
                    acceptedBody,
                    signature(acceptedBody, previousSecret, clock.instant()),
                    MediaType.APPLICATION_JSON
            );
            assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(accepted.getBody()).containsEntry("outcome", "APPLIED");

            webhookProperties.setSecrets(List.of(currentSecrets.getFirst()));
            Fixture rejectedFixture = unknownAuthorizationAttempt();
            byte[] rejectedBody = payload(
                    rejectedFixture,
                    "evt-rotation-rejected-" + rejectedFixture.intentId(),
                    "authorization.approved",
                    "auth-" + rejectedFixture.intentId(),
                    null,
                    null
            );
            ResponseEntity<Map> rejected = post(
                    "/v1/webhooks/simpsp",
                    rejectedBody,
                    signature(rejectedBody, previousSecret, clock.instant()),
                    MediaType.APPLICATION_JSON
            );
            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                    Long.class,
                    "evt-rotation-rejected-" + rejectedFixture.intentId()
            )).isZero();
        } finally {
            webhookProperties.setSecrets(currentSecrets);
        }
    }

    @Test
    void amountCurrencyAndReferenceMismatchesAreStoredAndVisibleToAdmins() throws Exception {
        for (String mismatch : List.of("amount", "currency", "reference")) {
            Fixture fixture = unknownAuthorizationAttempt();
            String eventId = "evt-mismatch-" + mismatch + "-" + fixture.intentId();
            String body = new String(payload(
                    fixture,
                    eventId,
                    "authorization.approved",
                    "auth-" + fixture.intentId(),
                    null,
                    null
            ), StandardCharsets.UTF_8);
            body = switch (mismatch) {
                case "amount" -> body.replace("\"amount_minor\":1500", "\"amount_minor\":1501");
                case "currency" -> body.replace("\"currency\":\"INR\"", "\"currency\":\"USD\"");
                case "reference" -> body.replace(
                        "\"reference\":\"" + fixture.intentId() + "\"",
                        "\"reference\":\"different-intent-reference\""
                );
                default -> throw new IllegalStateException(mismatch);
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ResponseEntity<Map> response = post(
                    "/v1/webhooks/simpsp", bytes, signature(bytes), MediaType.APPLICATION_JSON
            );

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("outcome", "MISMATCH");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ?",
                    String.class,
                    fixture.intentId()
            )).isEqualTo("UNKNOWN");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT processing_outcome FROM psp_webhook_event WHERE event_id = ?",
                    String.class,
                    eventId
            )).isEqualTo("MISMATCH");

            HttpHeaders adminHeaders = new HttpHeaders();
            adminHeaders.setBearerAuth(jwtFor("mismatch-admin", com.payroute.api.security.Role.ADMIN, null));
            ResponseEntity<Map> adminResponse = restTemplate.exchange(
                    "/v1/admin/webhook-events?outcome=MISMATCH&intentId=" + fixture.intentId(),
                    HttpMethod.GET,
                    new HttpEntity<>(adminHeaders),
                    Map.class
            );
            assertThat(adminResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((List<Map<String, Object>>) adminResponse.getBody().get("content")))
                    .anySatisfy(event -> assertThat(event.get("event_id")).isEqualTo(eventId));
        }
    }

    @Test
    void contradictoryAttemptStatesAndWrongCaptureAuthorizationAreQuarantined() throws Exception {
        for (String state : List.of("DECLINED", "REJECTED", "SUCCEEDED")) {
            Fixture fixture = unknownAuthorizationAttempt();
            String intentState = "SUCCEEDED".equals(state) ? "AUTHORISED" : "FAILED";
            ownerJdbcTemplate.update(
                    "UPDATE payment_intent SET state = ? WHERE id = ?",
                    intentState,
                    fixture.intentId()
            );
            ownerJdbcTemplate.update(
                    "UPDATE payment_attempt SET state = ?, psp_ref = ? WHERE id = ?",
                    state,
                    "SUCCEEDED".equals(state) ? "auth-" + fixture.intentId() : null,
                    fixture.attemptId()
            );
            boolean positiveEvent = !"SUCCEEDED".equals(state);
            String eventType = positiveEvent ? "authorization.approved" : "authorization.declined";
            byte[] body = payload(
                    fixture,
                    "evt-conflict-" + state + "-" + fixture.intentId(),
                    eventType,
                    "auth-" + fixture.intentId(),
                    null,
                    positiveEvent ? null : "do_not_honour"
            );
            ResponseEntity<Map> response = post(
                    "/v1/webhooks/simpsp", body, signature(body), MediaType.APPLICATION_JSON
            );

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("outcome", "CONFLICT");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_intent WHERE id = ?",
                    String.class,
                    fixture.intentId()
            )).isEqualTo(intentState);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT state FROM payment_attempt WHERE id = ?",
                    String.class,
                    fixture.attemptId()
            )).isEqualTo(state);
        }

        Fixture capture = unknownCaptureAttempt();
        byte[] wrongAuthorization = payload(
                capture,
                "evt-wrong-capture-auth-" + capture.intentId(),
                "capture.captured",
                "wrong-authorization",
                "capture-" + capture.intentId(),
                null
        );
        ResponseEntity<Map> captureResponse = post(
                "/v1/webhooks/simpsp",
                wrongAuthorization,
                signature(wrongAuthorization),
                MediaType.APPLICATION_JSON
        );
        assertThat(captureResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(captureResponse.getBody()).containsEntry("outcome", "CONFLICT");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                capture.intentId()
        )).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                capture.intentId()
        )).isZero();
    }

    @Test
    void failuresAfterEventInsertAndLedgerPostRollbackBeforeRedelivery() throws Exception {
        Fixture authorization = unknownAuthorizationAttempt();
        byte[] authorizationBody = payload(
                authorization,
                "evt-atomic-auth-" + authorization.intentId(),
                "authorization.approved",
                "auth-" + authorization.intentId(),
                null,
                null
        );
        String authorizationSignature = signature(authorizationBody);
        THROW_AFTER_EVENT_INSERT.set(true);
        ResponseEntity<Map> afterInsert = post(
                "/v1/webhooks/simpsp",
                authorizationBody,
                authorizationSignature,
                MediaType.APPLICATION_JSON
        );
        THROW_AFTER_EVENT_INSERT.set(false);
        assertThat(afterInsert.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-atomic-auth-" + authorization.intentId()
        )).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                authorization.intentId()
        )).isEqualTo("UNKNOWN");
        assertThat(post(
                "/v1/webhooks/simpsp",
                authorizationBody,
                authorizationSignature,
                MediaType.APPLICATION_JSON
        ).getBody()).containsEntry("outcome", "APPLIED");

        Fixture capture = unknownCaptureAttempt();
        byte[] captureBody = payload(
                capture,
                "evt-atomic-capture-" + capture.intentId(),
                "capture.captured",
                "auth-" + capture.intentId(),
                "capture-" + capture.intentId(),
                null
        );
        String captureSignature = signature(captureBody);
        THROW_AFTER_LEDGER_POST.set(true);
        ResponseEntity<Map> afterLedger = post(
                "/v1/webhooks/simpsp",
                captureBody,
                captureSignature,
                MediaType.APPLICATION_JSON
        );
        THROW_AFTER_LEDGER_POST.set(false);
        assertThat(afterLedger.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE event_id = ?",
                Long.class,
                "evt-atomic-capture-" + capture.intentId()
        )).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                capture.intentId()
        )).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                capture.intentId()
        )).isZero();
        assertThat(post(
                "/v1/webhooks/simpsp",
                captureBody,
                captureSignature,
                MediaType.APPLICATION_JSON
        ).getBody()).containsEntry("outcome", "APPLIED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                capture.intentId()
        )).isEqualTo(1L);
    }

    private Fixture unknownAuthorizationAttempt() {
        UUID merchantId = seedMerchant(
                "Webhook Merchant " + UUID.randomUUID(),
                "webhook-key-" + UUID.randomUUID(),
                MerchantStatus.ACTIVE
        );
        UUID intentId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        String idempotencyKey = "webhook-auth-" + intentId;
        Timestamp now = Timestamp.from(clock.instant());

        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_intent (
                    id, merchant_id, idempotency_key, request_hash, amount_minor, currency,
                    payment_method, state, version, refunded_amount_minor, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, 1500, 'INR', 'CARD', 'UNKNOWN', 3, 0, ?, ?)
                """,
                intentId,
                merchantId,
                "intent-" + intentId,
                "request-hash-" + intentId,
                now,
                now
        );
        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_attempt (
                    id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state,
                    request_hash, started_at, finished_at, outcome, error_code
                )
                VALUES (?, ?, 1, 'simpsp', ?, 'AUTH', 'UNKNOWN', ?, ?, ?, 'unknown', 'timeout')
                """,
                attemptId,
                intentId,
                idempotencyKey,
                "attempt-hash-" + intentId,
                now,
                now
        );
        return new Fixture(intentId, attemptId, merchantId, idempotencyKey);
    }

    private Fixture unknownCaptureAttempt() {
        UUID merchantId = seedMerchant(
                "Capture Webhook Merchant " + UUID.randomUUID(),
                "capture-webhook-key-" + UUID.randomUUID(),
                MerchantStatus.ACTIVE
        );
        UUID intentId = UUID.randomUUID();
        UUID authorizationAttemptId = UUID.randomUUID();
        UUID captureAttemptId = UUID.randomUUID();
        String idempotencyKey = "webhook-capture-" + intentId;
        Timestamp now = Timestamp.from(clock.instant());

        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_intent (
                    id, merchant_id, idempotency_key, request_hash, amount_minor, currency,
                    payment_method, state, version, refunded_amount_minor, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, 1500, 'INR', 'CARD', 'UNKNOWN', 4, 0, ?, ?)
                """,
                intentId,
                merchantId,
                "intent-" + intentId,
                "request-hash-" + intentId,
                now,
                now
        );
        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_attempt (
                    id, intent_id, attempt_no, psp, psp_idempotency_key, psp_ref, operation,
                    state, request_hash, started_at, finished_at, outcome
                )
                VALUES (?, ?, 1, 'simpsp', ?, ?, 'AUTH', 'SUCCEEDED', ?, ?, ?, 'approved')
                """,
                authorizationAttemptId,
                intentId,
                "webhook-auth-" + intentId,
                "auth-" + intentId,
                "auth-hash-" + intentId,
                now,
                now
        );
        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_attempt (
                    id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state,
                    request_hash, started_at, finished_at, outcome, error_code
                )
                VALUES (?, ?, 1, 'simpsp', ?, 'CAPTURE', 'UNKNOWN', ?, ?, ?, 'unknown', 'timeout')
                """,
                captureAttemptId,
                intentId,
                idempotencyKey,
                "capture-hash-" + intentId,
                now,
                now
        );
        return new Fixture(intentId, captureAttemptId, merchantId, idempotencyKey);
    }

    private byte[] payload(
            Fixture fixture,
            String eventId,
            String type,
            String authorizationId,
            String captureId,
            String declineCode
    ) {
        String captured = captureId == null ? "null" : "\"" + captureId + "\"";
        String declined = declineCode == null ? "null" : "\"" + declineCode + "\"";
        String body = """
                {"event_id":"%s","type":"%s","created_at":"%s","data":{"idempotency_key":"%s","reference":"%s","authorization_id":"%s","capture_id":%s,"amount_minor":1500,"currency":"INR","decline_code":%s}}
                """.formatted(
                eventId,
                type,
                clock.instant(),
                fixture.idempotencyKey(),
                fixture.intentId(),
                authorizationId,
                captured,
                declined
        ).trim();
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private String signature(byte[] body) throws Exception {
        return signature(body, webhookProperties.getSecrets().getFirst(), clock.instant());
    }

    private String signature(byte[] body, String secret, Instant signedAt) throws Exception {
        long timestamp = signedAt.getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(
                secret.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"
        ));
        mac.update(Long.toString(timestamp).getBytes(StandardCharsets.US_ASCII));
        mac.update((byte) '.');
        mac.update(body);
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
    }

    private ResponseEntity<Map> post(String path, byte[] body, String signature, MediaType contentType) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        if (signature != null) {
            headers.set("X-Sim-Signature", signature);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private List<ResponseEntity<Map>> postConcurrently(byte[] body, String signature, int count) throws Exception {
        List<Delivery> deliveries = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            deliveries.add(new Delivery(body, signature));
        }
        return postConcurrently(deliveries);
    }

    private List<ResponseEntity<Map>> postConcurrently(List<Delivery> deliveries) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(deliveries.size());
        CountDownLatch ready = new CountDownLatch(deliveries.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
        try {
            for (Delivery delivery : deliveries) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Webhook delivery barrier timed out");
                    }
                    return post(
                            "/v1/webhooks/simpsp",
                            delivery.body(),
                            delivery.signature(),
                            MediaType.APPLICATION_JSON
                    );
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ResponseEntity<Map>> responses = new ArrayList<>();
            for (Future<ResponseEntity<Map>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private record Fixture(UUID intentId, UUID attemptId, UUID merchantId, String idempotencyKey) {
    }
}
