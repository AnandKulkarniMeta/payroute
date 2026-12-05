package com.payroute.admin;

import com.payroute.admin.WebhookEventAdminController.WebhookEvent;
import com.payroute.admin.WebhookEventAdminController.WebhookEventPage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class WebhookEventAdminQueryService {

    private final JdbcTemplate jdbcTemplate;

    public WebhookEventAdminQueryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public WebhookEventPage find(
            String outcome,
            UUID intentId,
            Instant from,
            Instant to,
            int page,
            int size
    ) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> parameters = new ArrayList<>();
        if (outcome != null) {
            where.append(" AND processing_outcome = ?");
            parameters.add(outcome);
        }
        if (intentId != null) {
            where.append(" AND intent_id = ?");
            parameters.add(intentId);
        }
        if (from != null) {
            where.append(" AND received_at >= ?");
            parameters.add(Timestamp.from(from));
        }
        if (to != null) {
            where.append(" AND received_at <= ?");
            parameters.add(Timestamp.from(to));
        }

        long totalElements = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM psp_webhook_event" + where,
                Long.class,
                parameters.toArray()
        );
        List<Object> pageParameters = new ArrayList<>(parameters);
        pageParameters.add(size);
        pageParameters.add((long) page * size);
        List<WebhookEvent> content = jdbcTemplate.query(
                """
                SELECT id, psp, event_id, event_type, processing_outcome,
                       intent_id, attempt_id, received_at, details
                FROM psp_webhook_event
                """
                        + where
                        + " ORDER BY received_at DESC, id DESC LIMIT ? OFFSET ?",
                (resultSet, rowNum) -> new WebhookEvent(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("psp"),
                        resultSet.getString("event_id"),
                        resultSet.getString("event_type"),
                        resultSet.getString("processing_outcome"),
                        resultSet.getObject("intent_id", UUID.class),
                        resultSet.getObject("attempt_id", UUID.class),
                        resultSet.getTimestamp("received_at").toInstant(),
                        resultSet.getString("details")
                ),
                pageParameters.toArray()
        );
        int totalPages = (int) Math.ceil((double) totalElements / size);
        return new WebhookEventPage(content, page, size, totalElements, totalPages);
    }
}
