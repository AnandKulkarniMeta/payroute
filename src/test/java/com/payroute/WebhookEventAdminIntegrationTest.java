package com.payroute;

import com.payroute.api.security.Role;
import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriComponentsBuilder;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookEventAdminIntegrationTest extends AbstractPostgresIntegrationTest {

    @Test
    void adminEndpointFiltersAndPaginatesNewestFirst() {
        UUID merchantId = seedMerchant(
                "Webhook Admin Merchant " + UUID.randomUUID(),
                "webhook-admin-key-" + UUID.randomUUID(),
                MerchantStatus.ACTIVE
        );
        UUID intentId = createIntent(merchantId);
        Instant firstTime = Instant.parse("2026-05-01T10:00:00Z");
        Instant secondTime = Instant.parse("2026-05-02T10:00:00Z");
        Instant excludedTime = Instant.parse("2026-05-03T10:00:00Z");
        String firstEvent = "evt-admin-first-" + UUID.randomUUID();
        String secondEvent = "evt-admin-second-" + UUID.randomUUID();
        insertEvent(intentId, firstEvent, "APPLIED", firstTime);
        insertEvent(intentId, secondEvent, "APPLIED", secondTime);
        insertEvent(intentId, "evt-admin-excluded-" + UUID.randomUUID(), "MISMATCH", excludedTime);

        String url = UriComponentsBuilder.fromPath("/v1/admin/webhook-events")
                .queryParam("outcome", "APPLIED")
                .queryParam("intentId", intentId)
                .queryParam("from", firstTime)
                .queryParam("to", secondTime)
                .queryParam("page", 0)
                .queryParam("size", 1)
                .build()
                .encode()
                .toUriString();
        ResponseEntity<Map> firstPage = get(url, Role.ADMIN, null);
        ResponseEntity<Map> secondPage = get(
                url.replace("page=0", "page=1"),
                Role.OPS,
                null
        );

        assertThat(firstPage.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(firstPage.getBody()).containsEntry("page", 0)
                .containsEntry("size", 1)
                .containsEntry("totalElements", 2)
                .containsEntry("totalPages", 2);
        assertThat(content(firstPage)).singleElement().satisfies(event -> {
            assertThat(event.get("event_id")).isEqualTo(secondEvent);
            assertThat(event.get("event_type")).isEqualTo("authorization.approved");
            assertThat(event.get("processing_outcome")).isEqualTo("APPLIED");
            assertThat(event.get("intent_id")).isEqualTo(intentId.toString());
            assertThat(event).containsKeys(
                    "id", "psp", "attempt_id", "received_at", "details"
            );
        });
        assertThat(secondPage.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(content(secondPage)).singleElement()
                .satisfies(event -> assertThat(event.get("event_id")).isEqualTo(firstEvent));
    }

    @Test
    void onlyOpsAndAdminMayReadWebhookEvents() {
        UUID merchantId = seedMerchant(
                "Webhook Admin Roles Merchant " + UUID.randomUUID(),
                "webhook-admin-role-key-" + UUID.randomUUID(),
                MerchantStatus.ACTIVE
        );
        String path = "/v1/admin/webhook-events";

        assertThat(get(path, Role.OPS, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(path, Role.ADMIN, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(path, Role.MERCHANT, merchantId).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(path, Role.FINANCE, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<Map> unauthenticated = restTemplate.getForEntity(path, Map.class);
        assertThat(unauthenticated.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void invalidFiltersAndPaginationAreRejected() {
        String token = jwtFor("admin-validation", Role.ADMIN, null);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));

        ResponseEntity<Map> unsupportedOutcome = restTemplate.exchange(
                "/v1/admin/webhook-events?outcome=DUPLICATE",
                HttpMethod.GET,
                new HttpEntity<>(headers),
                Map.class
        );
        ResponseEntity<Map> invalidPage = restTemplate.exchange(
                "/v1/admin/webhook-events?page=-1",
                HttpMethod.GET,
                new HttpEntity<>(headers),
                Map.class
        );
        assertThat(unsupportedOutcome.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalidPage.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> content(ResponseEntity<Map> response) {
        return (List<Map<String, Object>>) response.getBody().get("content");
    }

    private ResponseEntity<Map> get(String path, Role role, UUID merchantId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtFor("webhook-admin-" + role.name().toLowerCase(), role, merchantId));
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private UUID createIntent(UUID merchantId) {
        UUID intentId = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.parse("2026-05-01T09:00:00Z"));
        ownerJdbcTemplate.update(
                """
                INSERT INTO payment_intent (
                    id, merchant_id, idempotency_key, request_hash, amount_minor, currency,
                    payment_method, state, version, refunded_amount_minor, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, 1500, 'INR', 'CARD', 'CREATED', 0, 0, ?, ?)
                """,
                intentId,
                merchantId,
                "admin-intent-" + intentId,
                "admin-request-hash-" + intentId,
                now,
                now
        );
        return intentId;
    }

    private void insertEvent(UUID intentId, String eventId, String outcome, Instant receivedAt) {
        Timestamp timestamp = Timestamp.from(receivedAt);
        ownerJdbcTemplate.update(
                """
                INSERT INTO psp_webhook_event (
                    id, psp, event_id, event_type, payload, signature_timestamp,
                    event_created_at, received_at, processed_at, processing_outcome,
                    intent_id, attempt_id, details
                )
                VALUES (?, 'simpsp', ?, 'authorization.approved', '{"test":true}'::jsonb,
                        ?, ?, ?, ?, ?, ?, NULL, ?)
                """,
                UUID.randomUUID(),
                eventId,
                timestamp,
                timestamp,
                timestamp,
                timestamp,
                outcome,
                intentId,
                "admin test event"
        );
    }
}
