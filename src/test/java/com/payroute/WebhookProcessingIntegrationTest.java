package com.payroute;

import com.payroute.intent.MerchantStatus;
import com.payroute.webhook.WebhookProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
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

import static org.assertj.core.api.Assertions.assertThat;

class WebhookProcessingIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private WebhookProperties webhookProperties;

    @Autowired
    private Clock clock;

    @Autowired
    private MeterRegistry meterRegistry;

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
                .isGreaterThanOrEqualTo(1.0);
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
        long timestamp = clock.instant().getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(
                webhookProperties.getSecrets().get(0).getBytes(StandardCharsets.UTF_8),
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

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private record Fixture(UUID intentId, UUID attemptId, UUID merchantId, String idempotencyKey) {
    }
}
