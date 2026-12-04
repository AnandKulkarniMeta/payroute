package com.payroute.intent;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Explicit SQL access for idempotency_record using JdbcTemplate.
 */
@Repository
public class IdempotencyRecordJdbcRepository {

    public record StoredRecord(String requestHash, int responseStatus, String responseBodyJson) {
    }

    private final JdbcTemplate jdbcTemplate;

    public IdempotencyRecordJdbcRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<StoredRecord> find(UUID merchantId, String endpoint, String key) {
        List<StoredRecord> rows = jdbcTemplate.query(
                """
                SELECT request_hash, response_status, response_body::text AS response_body_text
                FROM idempotency_record
                WHERE merchant_id = ? AND endpoint = ? AND key = ?
                """,
                (rs, rowNum) -> new StoredRecord(
                        rs.getString("request_hash"),
                        rs.getInt("response_status"),
                        rs.getString("response_body_text")
                ),
                merchantId,
                endpoint,
                key
        );
        return rows.stream().findFirst();
    }

    public void insert(UUID merchantId,
                       String endpoint,
                       String key,
                       String requestHash,
                       int responseStatus,
                       String responseBodyJson) {
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_record (merchant_id, endpoint, key, request_hash, response_status, response_body)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb))
                """,
                merchantId,
                endpoint,
                key,
                requestHash,
                responseStatus,
                responseBodyJson
        );
    }
}
