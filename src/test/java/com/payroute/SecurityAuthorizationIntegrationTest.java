package com.payroute;

import com.payroute.api.security.Role;
import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuthorizationIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final String SAMPLE_BODY = """
            {"amountMinor": 15000, "currency": "INR", "paymentMethod": "CARD", "bankCode": "HDFC"}
            """;

    @Test
    void testProfileDoesNotLoadDevSeedData() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchant WHERE id = '11111111-1111-1111-1111-111111111111'",
                Integer.class
        );
        assertThat(count).isZero();
    }

    @Test
    void unauthenticatedAndInvalidCredentialsReturn401ProblemJson() {
        ResponseEntity<Map> noAuthPost = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, jsonHeaders()),
                Map.class
        );
        assertThat(noAuthPost.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(noAuthPost.getHeaders().getContentType().toString()).contains("application/problem+json");

        ResponseEntity<Map> noAuthGet = restTemplate.getForEntity(
                "/v1/payment-intents/" + UUID.randomUUID(),
                Map.class
        );
        assertThat(noAuthGet.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        HttpHeaders badKeyHeaders = jsonHeaders();
        badKeyHeaders.set("X-API-Key", "nonexistent-key");
        badKeyHeaders.set("Idempotency-Key", "k1");
        ResponseEntity<Map> badKeyResp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, badKeyHeaders),
                Map.class
        );
        assertThat(badKeyResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        HttpHeaders badJwtHeaders = jsonHeaders();
        badJwtHeaders.setBearerAuth("not.a.valid.jwt");
        badJwtHeaders.set("Idempotency-Key", "k2");
        ResponseEntity<Map> badJwtResp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, badJwtHeaders),
                Map.class
        );
        assertThat(badJwtResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void sendingBothAuthorizationAndApiKeyHeadersReturns400() {
        String apiKey = "dual-key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Dual Header Merchant", apiKey, MerchantStatus.ACTIVE);
        String jwt = jwtFor("m-user", Role.MERCHANT, merchantId);

        HttpHeaders headers = jsonHeaders();
        headers.setBearerAuth(jwt);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", "dual-1");

        ResponseEntity<Map> resp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, headers),
                Map.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getHeaders().getContentType().toString()).contains("application/problem+json");
        assertThat(resp.getBody()).containsEntry("errorCode", "conflicting_auth_headers");
    }

    @Test
    void suspendedMerchantIsRejectedUnderBothApiKeyAndJwt() {
        String suspendedKey = "susp-key-" + UUID.randomUUID();
        UUID suspendedId = seedMerchant("Suspended Merchant", suspendedKey, MerchantStatus.SUSPENDED);
        String suspendedJwt = jwtFor("susp-sub", Role.MERCHANT, suspendedId);

        HttpHeaders apiKeyHeaders = jsonHeaders();
        apiKeyHeaders.set("X-API-Key", suspendedKey);
        apiKeyHeaders.set("Idempotency-Key", "s-1");
        ResponseEntity<Map> apiKeyResp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, apiKeyHeaders),
                Map.class
        );
        assertThat(apiKeyResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(apiKeyResp.getBody()).containsEntry("errorCode", "merchant_inactive");

        HttpHeaders jwtHeaders = jsonHeaders();
        jwtHeaders.setBearerAuth(suspendedJwt);
        jwtHeaders.set("Idempotency-Key", "s-2");
        ResponseEntity<Map> jwtResp = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, jwtHeaders),
                Map.class
        );
        assertThat(jwtResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(jwtResp.getBody()).containsEntry("errorCode", "merchant_inactive");
    }

    @Test
    void merchantCannotAccessAnotherMerchantsIntentAndInternalRolesHaveExpectedAccess() {
        String keyA = "key-a-" + UUID.randomUUID();
        UUID merchantA = seedMerchant("Merchant A", keyA, MerchantStatus.ACTIVE);
        String jwtA = jwtFor("user-a", Role.MERCHANT, merchantA);

        String keyB = "key-b-" + UUID.randomUUID();
        UUID merchantB = seedMerchant("Merchant B", keyB, MerchantStatus.ACTIVE);
        String jwtB = jwtFor("user-b", Role.MERCHANT, merchantB);

        // Merchant A creates via X-API-Key
        HttpHeaders createAHeaders = jsonHeaders();
        createAHeaders.set("X-API-Key", keyA);
        createAHeaders.set("Idempotency-Key", "a-1");
        ResponseEntity<PaymentIntentView> createdA = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, createAHeaders),
                PaymentIntentView.class
        );
        assertThat(createdA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID intentAId = createdA.getBody().id();

        // Merchant A can also create via MERCHANT JWT (merchantId derived strictly from JWT claim)
        HttpHeaders createAJwtHeaders = jsonHeaders();
        createAJwtHeaders.setBearerAuth(jwtA);
        createAJwtHeaders.set("Idempotency-Key", "a-2");
        ResponseEntity<PaymentIntentView> createdAJwt = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(SAMPLE_BODY, createAJwtHeaders),
                PaymentIntentView.class
        );
        assertThat(createdAJwt.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(createdAJwt.getBody().merchantId()).isEqualTo(merchantA);

        // Merchant B cannot read Merchant A's intent via X-API-Key or JWT (returns 404 IDOR protection)
        HttpHeaders getBKeyHeaders = new HttpHeaders();
        getBKeyHeaders.set("X-API-Key", keyB);
        ResponseEntity<Map> crossReadByKey = restTemplate.exchange(
                "/v1/payment-intents/" + intentAId,
                HttpMethod.GET,
                new HttpEntity<>(getBKeyHeaders),
                Map.class
        );
        assertThat(crossReadByKey.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        HttpHeaders getBJwtHeaders = new HttpHeaders();
        getBJwtHeaders.setBearerAuth(jwtB);
        ResponseEntity<Map> crossReadByJwt = restTemplate.exchange(
                "/v1/payment-intents/" + intentAId,
                HttpMethod.GET,
                new HttpEntity<>(getBJwtHeaders),
                Map.class
        );
        assertThat(crossReadByJwt.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // OPS, FINANCE, and ADMIN can GET any intent, but are forbidden (403) from POST /v1/payment-intents
        for (Role internalRole : new Role[]{Role.OPS, Role.FINANCE, Role.ADMIN}) {
            String token = jwtFor("staff-" + internalRole.name().toLowerCase(), internalRole, null);

            HttpHeaders postHeaders = jsonHeaders();
            postHeaders.setBearerAuth(token);
            postHeaders.set("Idempotency-Key", "staff-" + internalRole);
            ResponseEntity<Map> forbiddenPost = restTemplate.exchange(
                    "/v1/payment-intents",
                    HttpMethod.POST,
                    new HttpEntity<>(SAMPLE_BODY, postHeaders),
                    Map.class
            );
            assertThat(forbiddenPost.getStatusCode())
                    .as("Role %s must be forbidden from creating payment intents", internalRole)
                    .isEqualTo(HttpStatus.FORBIDDEN);

            HttpHeaders getHeaders = new HttpHeaders();
            getHeaders.setBearerAuth(token);
            ResponseEntity<PaymentIntentView> allowedGet = restTemplate.exchange(
                    "/v1/payment-intents/" + intentAId,
                    HttpMethod.GET,
                    new HttpEntity<>(getHeaders),
                    PaymentIntentView.class
            );
            assertThat(allowedGet.getStatusCode())
                    .as("Role %s must be allowed to read payment intents", internalRole)
                    .isEqualTo(HttpStatus.OK);
            assertThat(allowedGet.getBody().id()).isEqualTo(intentAId);
        }

        // OpenAPI docs endpoint is reachable
        ResponseEntity<String> openApi = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(openApi.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(openApi.getBody()).contains("/v1/payment-intents");
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
