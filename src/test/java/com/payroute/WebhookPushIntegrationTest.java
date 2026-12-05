package com.payroute;

import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.MerchantStatus;
import com.payroute.intent.PaymentState;
import com.payroute.psp.PspSimpspProperties;
import com.payroute.webhook.WebhookProperties;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.simpsp.base-url=http://127.0.0.1:1"
)
@ActiveProfiles("test")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebhookPushIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PspSimpspProperties pspProperties;

    @Autowired
    private WebhookProperties webhookProperties;

    @LocalServerPort
    private int appPort;

    private GenericContainer<?> simulator;

    @BeforeAll
    void startSimulatorAfterExposingApplicationPort() throws Exception {
        Testcontainers.exposeHostPorts(appPort);
        simulator = new GenericContainer<>(new ImageFromDockerfile().withFileFromPath(".", Path.of("simulator")))
                .withEnv("SIM_TEST_MODE", "true")
                .withExposedPorts(8000)
                .waitingFor(Wait.forHttp("/health").forPort(8000).withStartupTimeout(Duration.ofMinutes(3)));
        simulator.start();
        pspProperties.setBaseUrl(URI.create(
                "http://" + simulator.getHost() + ":" + simulator.getMappedPort(8000)
        ));

        String probe = """
                import http.client
                import socket

                host = "host.testcontainers.internal"
                port = %d
                address = socket.gethostbyname(host)
                print("DNS=" + address)
                with socket.create_connection((host, port), timeout=4):
                    print("TCP=connected")
                connection = http.client.HTTPConnection(host, port, timeout=4)
                connection.request(
                    "POST",
                    "/v1/webhooks/simpsp",
                    body=b"{}",
                    headers={"Content-Type": "application/json"},
                )
                response = connection.getresponse()
                response.read()
                print("HTTP=" + str(response.status))
                connection.close()
                assert response.status == 401
                """.formatted(appPort);
        var result = simulator.execInContainer("python", "-c", probe);
        assertThat(result.getExitCode())
                .as("Simulator-to-application probe stdout=%s stderr=%s",
                        result.getStdout(), result.getStderr())
                .isZero();
        assertThat(result.getStdout()).contains("DNS=", "TCP=connected", "HTTP=401");
        System.out.print("Simulator-to-application probe: " + result.getStdout().trim() + System.lineSeparator());
    }

    @AfterAll
    void stopSimulator() {
        if (simulator != null && simulator.isRunning()) {
            simulator.stop();
        }
    }

    @BeforeEach
    void resetSimulator() {
        simulatorPost("/sim/reset", null);
    }

    @Test
    void pushWebhookResolvesSilentAuthorization() {
        Fixture fixture = fixture();
        configurePushWebhooks(1000, 0.0);
        simulatorScenario("timeout_after_success");

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody().get("state")).isEqualTo("UNKNOWN");
        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(number(simulatorStats(), "deliveries_acked")).isEqualTo(1));
        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.AUTHORISED));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE intent_id = ? AND operation = 'AUTH'",
                String.class,
                fixture.intentId()
        )).isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT psp_ref FROM payment_attempt WHERE intent_id = ? AND operation = 'AUTH'",
                String.class,
                fixture.intentId()
        )).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT actor FROM state_transition WHERE intent_id = ? AND to_state = 'AUTHORISED'",
                String.class,
                fixture.intentId()
        )).isEqualTo("webhook");
    }

    @Test
    void droppedPushWebhookLeavesSilentAuthorizationUnknown() {
        Fixture fixture = fixture();
        configurePushWebhooks(100, 1.0);
        simulatorScenario("timeout_after_success");

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody().get("state")).isEqualTo("UNKNOWN");
        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(number(simulatorStats(), "deliveries_dropped")).isEqualTo(1));
        assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.UNKNOWN);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM payment_attempt WHERE intent_id = ? AND operation = 'AUTH'",
                String.class,
                fixture.intentId()
        )).isEqualTo("UNKNOWN");
    }

    private void configurePushWebhooks(int resultDelayMs, double dropProbability) {
        Map<String, Object> values = asMap(simulatorGet("/sim/config"));
        Map<String, Object> webhooks = asMap(values.get("webhooks"));
        webhooks.put("enabled", true);
        webhooks.put("target_url", "http://host.testcontainers.internal:" + appPort + "/v1/webhooks/simpsp");
        webhooks.put("secret", webhookProperties.getSecrets().getFirst());
        webhooks.put("delivery_mode", "push");
        webhooks.put("pending_events_enabled", false);
        webhooks.put("pending_delay_ms", 0);
        webhooks.put("result_delay_ms", resultDelayMs);
        webhooks.put("jitter_ms", 0);
        webhooks.put("duplicate_probability", 0.0);
        webhooks.put("duplicate_delay_ms", 0);
        webhooks.put("drop_probability", dropProbability);
        webhooks.put("max_delivery_attempts", 3);
        webhooks.put("retry_backoff_ms", 50);
        simulatorPost("/sim/config", values);

        Map<String, Object> appliedConfig = asMap(simulatorGet("/sim/config"));
        Map<String, Object> appliedWebhooks = asMap(appliedConfig.get("webhooks"));
        assertThat(appliedWebhooks.get("target_url"))
                .isEqualTo("http://host.testcontainers.internal:" + appPort + "/v1/webhooks/simpsp");
        assertThat(appliedWebhooks.get("enabled")).isEqualTo(true);
        assertThat(appliedWebhooks.get("delivery_mode")).isEqualTo("push");
        assertThat(appliedWebhooks.get("secret").equals(webhookProperties.getSecrets().getFirst())).isTrue();
    }

    private void simulatorScenario(String scenario) {
        Map<String, Object> values = asMap(simulatorGet("/sim/config"));
        values.put("forced_scenario", scenario);
        values.put("fixed_latency_ms", 0);
        values.put("timeout_delay_ms", 3000);
        simulatorPost("/sim/config", values);
    }

    private Fixture fixture() {
        String apiKey = "webhook-push-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Webhook Push Merchant", apiKey, MerchantStatus.ACTIVE);
        String criteria = """
                {"currency":"INR","min_amount_minor":1000,"max_amount_minor":5000,
                 "merchant_id":"%s","payment_method":"UPI","bank_code":"HDFC"}
                """.formatted(merchantId);
        ownerJdbcTemplate.update(
                "INSERT INTO routing_rule (id, priority, match, psp_order, active) "
                        + "VALUES (?, 100, ?::jsonb, ARRAY['simpsp'], TRUE)",
                UUID.randomUUID(),
                criteria
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", "order-" + UUID.randomUUID());
        ResponseEntity<PaymentIntentView> created = rest.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(
                        "{\"amountMinor\":1200,\"currency\":\"INR\",\"paymentMethod\":\"UPI\",\"bankCode\":\"HDFC\"}",
                        headers
                ),
                PaymentIntentView.class
        );
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        return new Fixture(apiKey, created.getBody().id());
    }

    private ResponseEntity<Map> confirm(Fixture fixture) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", fixture.apiKey());
        return rest.exchange(
                "/v1/payment-intents/" + fixture.intentId() + "/confirm",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
    }

    private PaymentIntentView getIntent(Fixture fixture) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", fixture.apiKey());
        return rest.exchange(
                "/v1/payment-intents/" + fixture.intentId(),
                HttpMethod.GET,
                new HttpEntity<>(headers),
                PaymentIntentView.class
        ).getBody();
    }

    private Map<String, Object> simulatorStats() {
        return asMap(simulatorGet("/sim/stats"));
    }

    private Object simulatorGet(String path) {
        return rest.getForObject(simulatorUrl(path), Object.class);
    }

    private Object simulatorPost(String path, Object body) {
        return rest.postForObject(simulatorUrl(path), body, Object.class);
    }

    private String simulatorUrl(String path) {
        return "http://" + simulator.getHost() + ":" + simulator.getMappedPort(8000) + path;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static int number(Map<String, Object> values, String key) {
        return ((Number) values.get(key)).intValue();
    }

    private record Fixture(String apiKey, UUID intentId) {
    }
}
