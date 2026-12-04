package com.payroute;

import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentAttemptCaptureIndexIntegrationTest extends AbstractPostgresIntegrationTest {

    @Test
    void onlyOnePendingCaptureAttemptMayExistPerIntentAndTerminalAttemptCanBeRetried() {
        Fixture fixture = fixture();
        insertAttempt(fixture, "CAPTURE", 1, "PENDING");

        assertThatThrownBy(() -> insertAttempt(fixture, "CAPTURE", 2, "PENDING"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_one_pending_capture_attempt_per_intent");

        jdbcTemplate.update(
                "UPDATE payment_attempt SET state = 'REJECTED' WHERE intent_id = ? AND operation = 'CAPTURE'",
                fixture.intentId()
        );
        insertAttempt(fixture, "CAPTURE", 2, "PENDING");
        insertAttempt(fixture, "AUTH", 1, "PENDING");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM payment_attempt WHERE intent_id = ? AND state = 'PENDING'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(2);
    }

    private Fixture fixture() {
        String suffix = UUID.randomUUID().toString();
        UUID merchantId = seedMerchant(
                "Pending capture index test",
                "pending-capture-api-key-" + suffix,
                MerchantStatus.ACTIVE
        );
        UUID intentId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO payment_intent (
                    id, merchant_id, idempotency_key, request_hash, amount_minor,
                    currency, payment_method, state
                )
                VALUES (?, ?, ?, ?, 1200, 'INR', 'UPI', 'AUTHORISED')
                """,
                intentId,
                merchantId,
                "pending-capture-intent-" + suffix,
                "request-hash-" + suffix
        );
        return new Fixture(intentId);
    }

    private void insertAttempt(Fixture fixture, String operation, int attemptNo, String state) {
        String suffix = UUID.randomUUID().toString();
        jdbcTemplate.update(
                """
                INSERT INTO payment_attempt (
                    id, intent_id, attempt_no, psp, psp_idempotency_key,
                    operation, state, request_hash, started_at
                )
                VALUES (?, ?, ?, 'simpsp', ?, ?, ?, ?, NOW())
                """,
                UUID.randomUUID(),
                fixture.intentId(),
                attemptNo,
                "pending-capture-" + operation.toLowerCase() + "-" + suffix,
                operation,
                state,
                "request-hash-" + suffix
        );
    }

    private record Fixture(UUID intentId) {
    }
}
