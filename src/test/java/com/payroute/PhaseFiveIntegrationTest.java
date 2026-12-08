package com.payroute;

import com.payroute.api.security.Role;
import com.payroute.intent.MerchantStatus;
import com.payroute.intent.PaymentResolver;
import com.payroute.psp.AuthRequest;
import com.payroute.psp.PspSimpsp2Properties;
import com.payroute.psp.PspSimpspProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Execution(ExecutionMode.SAME_THREAD)
class PhaseFiveIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final ImageFromDockerfile SIMULATOR_IMAGE =
            new ImageFromDockerfile().withFileFromPath(".", Path.of("simulator"));
    private static final GenericContainer<?> SIMULATOR = simulatorContainer(1);
    private static final GenericContainer<?> SIMULATOR2 = simulatorContainer(2);

    static {
        SIMULATOR.start();
        SIMULATOR2.start();
    }

    @Autowired
    private PspSimpspProperties simpspProperties;

    @Autowired
    private PspSimpsp2Properties simpsp2Properties;

    @Autowired
    private PaymentResolver resolver;

    @BeforeEach
    void resetProviders() {
        simpspProperties.setBaseUrl(URI.create(simulatorUrl(SIMULATOR)));
        simpsp2Properties.setBaseUrl(URI.create(simulatorUrl(SIMULATOR2)));
        ownerJdbcTemplate.update(
                "UPDATE payment_attempt SET lease_until = NOW() + INTERVAL '1 hour' "
                        + "WHERE state IN ('PENDING', 'UNKNOWN')"
        );
        simulatorPost(SIMULATOR, "/sim/reset");
        simulatorPost(SIMULATOR2, "/sim/reset");
        configure(SIMULATOR, Map.of(
                "forced_scenario", "approve",
                "fixed_latency_ms", 0
        ));
        configure(SIMULATOR2, Map.of(
                "forced_scenario", "approve",
                "fixed_latency_ms", 0
        ));
    }

    @Test
    void retriesOnSecondProviderOnlyAfterDefinitePreSendFailure() {
        Fixture fixture = fixture();
        simpspProperties.setBaseUrl(URI.create("http://127.0.0.1:1"));

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getBody()).containsEntry("state", "AUTHORISED");
        assertThat(attemptRows(fixture.intentId()))
                .extracting(row -> row.get("psp") + ":" + row.get("state"))
                .containsExactly("simpsp:REJECTED", "simpsp2:SUCCEEDED");
        assertThat(number(simulatorStats(SIMULATOR2), "requests_received")).isEqualTo(1);
    }

    @Test
    void doesNotFailOverWhenAuthorizationOutcomeIsUnknown() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_after_success",
                "timeout_delay_ms", 0
        ));

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).containsEntry("state", "UNKNOWN");
        assertThat(attemptRows(fixture.intentId())).hasSize(1);
        assertThat(number(simulatorStats(SIMULATOR2), "requests_received")).isZero();
    }

    @Test
    void doesNotFailOverForAValidDecline() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of("forced_scenario", "decline"));

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getBody()).containsEntry("state", "FAILED");
        assertThat(attemptRows(fixture.intentId())).hasSize(1);
        assertThat(number(simulatorStats(SIMULATOR2), "requests_received")).isZero();
    }

    @Test
    void resolvesSilentAuthorizationFromTheOriginalProviderStatus() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_after_success",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("AUTHORISED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT actor FROM state_transition WHERE intent_id = ? AND to_state = 'AUTHORISED'",
                String.class,
                fixture.intentId()
        )).isEqualTo("resolver");
        assertThat(number(simulatorStats(SIMULATOR2), "requests_received")).isZero();
    }

    @Test
    void resendsTheSameAuthorizationKeyOnlyAfterStructuredNotFoundAndGraceAge() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_before_processing",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");
        backdateAttempt(fixture.intentId(), "AUTH", 3);
        configure(SIMULATOR, Map.of("forced_scenario", "approve"));

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("AUTHORISED");
        assertThat(attemptRows(fixture.intentId())).hasSize(1);
        assertThat(number(simulatorStats(SIMULATOR), "requests_received")).isEqualTo(2);
    }

    @Test
    void unavailableEnquiryBacksOffWithoutResending() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_before_processing",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");
        configure(SIMULATOR, Map.of("status_enquiry_failure_rate", 1.0));

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("UNKNOWN");
        assertThat(number(simulatorStats(SIMULATOR), "requests_received")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT resolution_count FROM payment_attempt WHERE intent_id = ?",
                Integer.class,
                fixture.intentId()
        )).isEqualTo(1);
    }

    @Test
    void crashPendingAuthorizationIsMarkedUnknownBeforeEnquiry() {
        Fixture fixture = fixture();
        String idempotencyKey = "payroute-" + fixture.intentId() + "-auth-1";
        AuthRequest request = new AuthRequest(fixture.intentId().toString(), 1200, "INR");
        jdbcTemplate.update(
                "UPDATE payment_intent SET state = 'AUTH_PENDING', version = version + 1 WHERE id = ?",
                fixture.intentId()
        );
        jdbcTemplate.update(
                """
                INSERT INTO payment_attempt
                    (id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state, request_hash, started_at)
                VALUES (?, ?, 1, 'simpsp', ?, 'AUTH', 'PENDING', ?, NOW() - INTERVAL '3 seconds')
                """,
                UUID.randomUUID(),
                fixture.intentId(),
                idempotencyKey,
                request.requestHash()
        );
        configure(SIMULATOR, Map.of("status_enquiry_failure_rate", 1.0));

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE intent_id = ? AND operation = 'AUTH'",
                String.class,
                fixture.intentId()
        )).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT cause || ':' || actor FROM state_transition "
                        + "WHERE intent_id = ? AND to_state = 'UNKNOWN'",
                String.class,
                fixture.intentId()
        )).isEqualTo("crash_recovery_detected:resolver");
    }

    @Test
    void doesNotClaimFreshPendingAuthorizationAsCrashRecovery() {
        Fixture fixture = fixture();
        AuthRequest request = new AuthRequest(fixture.intentId().toString(), 1200, "INR");
        jdbcTemplate.update(
                "UPDATE payment_intent SET state = 'AUTH_PENDING', version = version + 1 WHERE id = ?",
                fixture.intentId()
        );
        jdbcTemplate.update(
                """
                INSERT INTO payment_attempt
                    (id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state, request_hash, started_at)
                VALUES (?, ?, 1, 'simpsp', ?, 'AUTH', 'PENDING', ?, NOW())
                """,
                UUID.randomUUID(),
                fixture.intentId(),
                "payroute-" + fixture.intentId() + "-auth-1",
                request.requestHash()
        );

        assertThat(resolver.runOnce()).isZero();
        assertThat(intentState(fixture.intentId())).isEqualTo("AUTH_PENDING");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE intent_id = ? AND operation = 'AUTH'",
                String.class,
                fixture.intentId()
        )).isEqualTo("PENDING");
    }

    @Test
    void resolvesSilentCaptureAndPostsBalancedLedgerEntry() {
        Fixture fixture = fixture();
        assertThat(confirm(fixture).getBody()).containsEntry("state", "AUTHORISED");
        configure(SIMULATOR, Map.of(
                "forced_capture_scenario", "timeout_after_success",
                "timeout_delay_ms", 0
        ));

        assertThat(capture(fixture).getBody()).containsEntry("state", "UNKNOWN");
        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("CAPTURED");
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT SUM(p.debit_minor) = SUM(p.credit_minor)
                FROM posting p JOIN ledger_entry e ON e.id = p.entry_id
                WHERE e.intent_id = ? AND e.entry_type = 'CAPTURE'
                """,
                Boolean.class,
                fixture.intentId()
        )).isTrue();
    }

    @Test
    void resendsBeforeProcessingCaptureWithOriginalIdempotencyKeyAfterGraceAge() {
        Fixture fixture = fixture();
        assertThat(confirm(fixture).getBody()).containsEntry("state", "AUTHORISED");
        configure(SIMULATOR, Map.of(
                "forced_capture_scenario", "timeout_before_processing",
                "timeout_delay_ms", 0
        ));
        assertThat(capture(fixture).getBody()).containsEntry("state", "UNKNOWN");
        backdateAttempt(fixture.intentId(), "CAPTURE", 3);
        configure(SIMULATOR, Map.of("forced_capture_scenario", "capture_success"));

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("CAPTURED");
        assertThat(number(simulatorStats(SIMULATOR), "capture_requests_received")).isEqualTo(2);
    }

    @Test
    void refusesToResendWhenCanonicalRequestHashNoLongerMatches() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_before_processing",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");
        backdateAttempt(fixture.intentId(), "AUTH", 3);
        jdbcTemplate.update(
                "UPDATE payment_attempt SET request_hash = ? WHERE intent_id = ? AND operation = 'AUTH'",
                "0".repeat(64),
                fixture.intentId()
        );

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("UNKNOWN");
        assertThat(number(simulatorStats(SIMULATOR), "requests_received")).isEqualTo(1);
    }

    @Test
    void movesLongUnresolvedPaymentToManualReviewWithoutAnotherPspCall() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_before_processing",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");
        jdbcTemplate.update(
                "UPDATE payment_attempt SET started_at = NOW() - INTERVAL '11 seconds' WHERE intent_id = ?",
                fixture.intentId()
        );
        int requestsBefore = number(simulatorStats(SIMULATOR), "requests_received");

        assertThat(resolver.runOnce()).isEqualTo(1);

        assertThat(intentState(fixture.intentId())).isEqualTo("MANUAL_REVIEW");
        assertThat(number(simulatorStats(SIMULATOR), "requests_received")).isEqualTo(requestsBefore);
    }

    @Test
    void skipsAttemptWithAnActiveLease() {
        Fixture fixture = silentAuthorization();
        jdbcTemplate.update(
                "UPDATE payment_attempt SET lease_until = NOW() + INTERVAL '1 minute' WHERE intent_id = ?",
                fixture.intentId()
        );
        int requestsBefore = number(simulatorStats(SIMULATOR), "requests_received");

        assertThat(resolver.runOnce()).isZero();

        assertThat(number(simulatorStats(SIMULATOR), "requests_received")).isEqualTo(requestsBefore);
    }

    @Test
    void skipsAttemptWhoseNextResolutionTimeIsNotDue() {
        Fixture fixture = silentAuthorization();
        jdbcTemplate.update(
                "UPDATE payment_attempt SET next_resolution_at = NOW() + INTERVAL '1 minute' WHERE intent_id = ?",
                fixture.intentId()
        );

        assertThat(resolver.runOnce()).isZero();
        assertThat(intentState(fixture.intentId())).isEqualTo("UNKNOWN");
    }

    @Test
    void adminHealthIsRestrictedToOpsAndReportsBothProviders() {
        ResponseEntity<Map> anonymous = restTemplate.getForEntity("/v1/admin/psp-health", Map.class);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);

        UUID merchantId = seedMerchant(
                "Phase Five admin role test merchant",
                "phase5-admin-role-" + UUID.randomUUID(),
                MerchantStatus.ACTIVE
        );
        HttpHeaders merchantHeaders = new HttpHeaders();
        merchantHeaders.setBearerAuth(jwtFor("merchant-user", Role.MERCHANT, merchantId));
        ResponseEntity<Map> merchant = restTemplate.exchange(
                "/v1/admin/psp-health", HttpMethod.GET, new HttpEntity<>(merchantHeaders), Map.class
        );
        assertThat(merchant.getStatusCode().value()).isEqualTo(403);

        HttpHeaders opsHeaders = new HttpHeaders();
        opsHeaders.setBearerAuth(jwtFor("ops-user", Role.OPS, null));
        ResponseEntity<Map> ops = restTemplate.exchange(
                "/v1/admin/psp-health", HttpMethod.GET, new HttpEntity<>(opsHeaders), Map.class
        );
        assertThat(ops.getStatusCode().value()).isEqualTo(200);
        assertThat((List<Map<String, Object>>) ops.getBody().get("providers"))
                .extracting(provider -> provider.get("psp"))
                .containsExactly("simpsp", "simpsp2");
    }

    private Fixture silentAuthorization() {
        Fixture fixture = fixture();
        configure(SIMULATOR, Map.of(
                "forced_scenario", "timeout_after_success",
                "timeout_delay_ms", 0
        ));
        assertThat(confirm(fixture).getBody()).containsEntry("state", "UNKNOWN");
        return fixture;
    }

    private Fixture fixture() {
        String apiKey = "phase5-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Phase Five Store", apiKey, MerchantStatus.ACTIVE);
        String criteria = """
                {"currency":"INR","min_amount_minor":1000,"max_amount_minor":5000,
                 "merchant_id":"%s","payment_method":"UPI","bank_code":"HDFC"}
                """.formatted(merchantId);
        ownerJdbcTemplate.update(
                "INSERT INTO routing_rule (id, priority, match, psp_order, active) "
                        + "VALUES (?, 100, ?::jsonb, ARRAY['simpsp', 'simpsp2'], TRUE)",
                UUID.randomUUID(),
                criteria
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", "order-" + UUID.randomUUID());
        ResponseEntity<Map> created = restTemplate.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(
                        "{\"amountMinor\":1200,\"currency\":\"INR\","
                                + "\"paymentMethod\":\"UPI\",\"bankCode\":\"HDFC\"}",
                        headers
                ),
                Map.class
        );
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        return new Fixture(apiKey, merchantId, UUID.fromString(created.getBody().get("id").toString()));
    }

    private ResponseEntity<Map> confirm(Fixture fixture) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", fixture.apiKey());
        return restTemplate.exchange(
                "/v1/payment-intents/" + fixture.intentId() + "/confirm",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
    }

    private ResponseEntity<Map> capture(Fixture fixture) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", fixture.apiKey());
        return restTemplate.exchange(
                "/v1/payment-intents/" + fixture.intentId() + "/capture",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
    }

    private List<Map<String, Object>> attemptRows(UUID intentId) {
        return jdbcTemplate.queryForList(
                "SELECT psp, state FROM payment_attempt WHERE intent_id = ? ORDER BY attempt_no",
                intentId
        );
    }

    private String intentState(UUID intentId) {
        return jdbcTemplate.queryForObject(
                "SELECT state FROM payment_intent WHERE id = ?",
                String.class,
                intentId
        );
    }

    private void backdateAttempt(UUID intentId, String operation, int seconds) {
        jdbcTemplate.update(
                "UPDATE payment_attempt SET started_at = NOW() - (? * INTERVAL '1 second') "
                        + "WHERE intent_id = ? AND operation = ?",
                seconds,
                intentId,
                operation
        );
    }

    private void configure(GenericContainer<?> simulator, Map<String, Object> values) {
        Map<String, Object> config = asMap(simulatorGet(simulator, "/sim/config"));
        config.putAll(values);
        simulatorPost(simulator, "/sim/config", config);
    }

    private Map<String, Object> simulatorStats(GenericContainer<?> simulator) {
        return asMap(simulatorGet(simulator, "/sim/stats"));
    }

    private Object simulatorGet(GenericContainer<?> simulator, String path) {
        return restTemplate.getForObject(simulatorUrl(simulator) + path, Object.class);
    }

    private Object simulatorPost(GenericContainer<?> simulator, String path) {
        return restTemplate.postForObject(simulatorUrl(simulator) + path, null, Object.class);
    }

    private Object simulatorPost(GenericContainer<?> simulator, String path, Object body) {
        return restTemplate.postForObject(simulatorUrl(simulator) + path, body, Object.class);
    }

    private String simulatorUrl(GenericContainer<?> simulator) {
        return "http://" + simulator.getHost() + ":" + simulator.getMappedPort(8000);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private int number(Map<String, Object> values, String key) {
        return ((Number) values.get(key)).intValue();
    }

    private static GenericContainer<?> simulatorContainer(int seed) {
        return new GenericContainer<>(SIMULATOR_IMAGE)
                .withEnv("SIM_TEST_MODE", "true")
                .withEnv("SIM_SEED", String.valueOf(seed))
                .withExposedPorts(8000)
                .waitingFor(Wait.forHttp("/health").forPort(8000).withStartupTimeout(Duration.ofMinutes(3)));
    }

    private record Fixture(String apiKey, UUID merchantId, UUID intentId) {
    }
}
