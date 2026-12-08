package com.payroute.admin;

import com.payroute.psp.PspCircuitBreakers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/v1/admin/psp-health")
@PreAuthorize("hasAnyRole('OPS', 'ADMIN')")
public class PspHealthAdminController {

    private final PspCircuitBreakers circuitBreakers;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public PspHealthAdminController(PspCircuitBreakers circuitBreakers, JdbcTemplate jdbcTemplate, Clock clock) {
        this.circuitBreakers = circuitBreakers;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @GetMapping
    public PspHealth getHealth() {
        Instant now = clock.instant();
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbcTemplate.query(
                """
                SELECT i.state, COUNT(*) AS attempt_count
                FROM payment_attempt a
                JOIN payment_intent i ON i.id = a.intent_id
                WHERE a.state IN ('PENDING', 'UNKNOWN')
                  AND i.state IN ('AUTH_PENDING', 'CAPTURE_PENDING', 'UNKNOWN')
                GROUP BY i.state
                ORDER BY i.state
                """,
                (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                    counts.put(row.getString("state"), row.getLong("attempt_count"));
                }
        );
        java.sql.Timestamp oldestTimestamp = jdbcTemplate.queryForObject(
                """
                SELECT MIN(a.started_at)
                FROM payment_attempt a
                JOIN payment_intent i ON i.id = a.intent_id
                WHERE a.state IN ('PENDING', 'UNKNOWN')
                  AND i.state IN ('AUTH_PENDING', 'CAPTURE_PENDING', 'UNKNOWN')
                """,
                java.sql.Timestamp.class
        );
        Instant oldest = oldestTimestamp == null ? null : oldestTimestamp.toInstant();
        long oldestAgeSeconds = oldest == null ? 0 : Math.max(0, Duration.between(oldest, now).toSeconds());
        List<PspCircuitBreakers.Health> providers = circuitBreakers.health();
        return new PspHealth(
                providers,
                Map.copyOf(counts),
                oldestAgeSeconds,
                circuitBreakers.failoverCount(),
                circuitBreakers.resolverOutcomes()
        );
    }

    public record PspHealth(
            List<PspCircuitBreakers.Health> providers,
            Map<String, Long> resolverBacklogCounts,
            long oldestUnresolvedAgeSeconds,
            double failoverCount,
            Map<String, Double> resolverOutcomes
    ) {
    }
}
