package com.payroute;

import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.MerchantStatus;
import com.payroute.intent.PaymentAttemptEntity;
import com.payroute.intent.PaymentAttemptRepository;
import com.payroute.intent.PaymentState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ConfirmConnectionRefusedIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final int CLOSED_PORT = allocateClosedPort();

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PaymentAttemptRepository attemptRepository;

    @DynamicPropertySource
    static void pspProperties(DynamicPropertyRegistry registry) {
        registry.add("psp.simpsp.base-url", () -> "http://127.0.0.1:" + CLOSED_PORT);
    }

    @Test
    void connectionRefusedIsDefiniteFailureWithoutASecondPsp() {
        String apiKey = "connection-refused-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Closed Port Merchant", apiKey, MerchantStatus.ACTIVE);
        ownerJdbcTemplate.update(
                "INSERT INTO routing_rule (id, priority, match, psp_order, active) "
                        + "VALUES (?, 1, ?::jsonb, ARRAY['simpsp'], TRUE)",
                UUID.randomUUID(),
                """
                {"currency":"INR","min_amount_minor":1,"max_amount_minor":null,
                 "merchant_id":"%s","payment_method":"UPI","bank_code":"HDFC"}
                """.formatted(merchantId)
        );

        HttpHeaders createHeaders = new HttpHeaders();
        createHeaders.setContentType(MediaType.APPLICATION_JSON);
        createHeaders.set("X-API-Key", apiKey);
        createHeaders.set("Idempotency-Key", "order-" + UUID.randomUUID());
        PaymentIntentView created = rest.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(
                        "{\"amountMinor\":1200,\"currency\":\"INR\",\"paymentMethod\":\"UPI\",\"bankCode\":\"HDFC\"}",
                        createHeaders
                ),
                PaymentIntentView.class
        ).getBody();

        HttpHeaders confirmHeaders = new HttpHeaders();
        confirmHeaders.set("X-API-Key", apiKey);
        ResponseEntity<Map> response = rest.exchange(
                "/v1/payment-intents/" + created.id() + "/confirm",
                HttpMethod.POST,
                new HttpEntity<>(confirmHeaders),
                Map.class
        );

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("FAILED");
        assertThat(response.getBody().get("failureCode")).isEqualTo("connection_refused");
        assertThat(attemptRepository.findByIntentIdOrderByStartedAtAsc(created.id()))
                .singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.getState()).isEqualTo("REJECTED");
                    assertThat(attempt.getErrorCode()).isEqualTo("connection_refused");
                });
    }

    private static int allocateClosedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
