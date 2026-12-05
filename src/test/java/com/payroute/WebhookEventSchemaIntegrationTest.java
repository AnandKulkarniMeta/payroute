package com.payroute;

import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class WebhookEventSchemaIntegrationTest extends AbstractPostgresIntegrationTest {

    @Test
    void migrationCreatesTheRequiredImmutableEventShapeAndIndexes() {
        List<String> columns = jdbcTemplate.queryForList(
                """
                SELECT column_name
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'psp_webhook_event'
                ORDER BY ordinal_position
                """,
                String.class
        );
        assertThat(columns).containsExactly(
                "id",
                "psp",
                "event_id",
                "event_type",
                "payload",
                "signature_timestamp",
                "event_created_at",
                "received_at",
                "processed_at",
                "processing_outcome",
                "intent_id",
                "attempt_id",
                "details"
        );

        List<String> indexes = jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'psp_webhook_event'",
                String.class
        );
        assertThat(indexes).contains(
                "uq_psp_webhook_event_psp_event",
                "idx_psp_webhook_event_intent",
                "idx_psp_webhook_event_outcome_received"
        );
        assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
                .isEqualTo("payroute_app");
    }

    @Test
    void applicationRoleCanInsertEventsButCannotUpdateOrDeleteThem() {
        UUID id = UUID.randomUUID();
        String eventId = UUID.randomUUID().toString();
        insertEvent(id, eventId, "APPLIED");

        Throwable updateFailure = catchThrowable(() -> jdbcTemplate.update(
                "UPDATE psp_webhook_event SET details = 'tampered' WHERE id = ?",
                id
        ));
        Throwable deleteFailure = catchThrowable(() -> jdbcTemplate.update(
                "DELETE FROM psp_webhook_event WHERE id = ?",
                id
        ));

        assertThat(updateFailure).hasStackTraceContaining("permission denied");
        assertThat(deleteFailure).hasStackTraceContaining("permission denied");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE id = ?",
                Long.class,
                id
        )).isEqualTo(1);
    }

    @Test
    void processingOutcomeConstraintRejectsUnspecifiedValues() {
        UUID id = UUID.randomUUID();
        String eventId = UUID.randomUUID().toString();

        Throwable failure = catchThrowable(() -> insertEvent(id, eventId, "DUPLICATE"));

        assertThat(failure).hasStackTraceContaining("chk_psp_webhook_event_processing_outcome");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event WHERE id = ?",
                Long.class,
                id
        )).isZero();
    }

    private void insertEvent(UUID id, String eventId, String outcome) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                """
                INSERT INTO psp_webhook_event (
                    id, psp, event_id, event_type, payload, signature_timestamp,
                    event_created_at, received_at, processed_at, processing_outcome,
                    intent_id, attempt_id, details
                )
                VALUES (?, 'simpsp', ?, 'authorization.approved', ?::jsonb, ?, NULL, ?, ?, ?, NULL, NULL, NULL)
                """,
                id,
                eventId,
                "{\"event_id\":\"" + eventId + "\"}",
                now,
                now,
                now,
                outcome
        );
    }
}
