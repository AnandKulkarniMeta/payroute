package com.payroute.ledger;

import com.payroute.AbstractPostgresIntegrationTest;
import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerPerformanceRun extends AbstractPostgresIntegrationTest {

    private static final int ENTRY_COUNT = 150_000;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void insertsThreeHundredThousandPostingsWithLedgerTriggersEnabled() {
        String prefix = "ledger-perf-" + UUID.randomUUID();
        UUID merchantId = seedMerchant(
                "Ledger performance run",
                "ledger-performance-api-key-" + prefix,
                MerchantStatus.ACTIVE
        );
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();
        String debitAccountCode = "PSP_RECEIVABLE:perf-" + prefix + ":INR";
        String creditAccountCode = "MERCHANT_PAYABLE:" + merchantId + ":INR";
        jdbcTemplate.update(
                "INSERT INTO account (id, code, type, normal_side, currency) VALUES (?, ?, 'ASSET', 'DEBIT', 'INR')",
                debitAccountId,
                debitAccountCode
        );
        jdbcTemplate.update(
                """
                INSERT INTO account (id, code, type, normal_side, currency)
                VALUES (?, ?, 'LIABILITY', 'CREDIT', 'INR')
                """,
                creditAccountId,
                creditAccountCode
        );

        long start = System.nanoTime();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.update(
                    """
                    INSERT INTO payment_intent (
                        id, merchant_id, idempotency_key, request_hash, amount_minor,
                        currency, payment_method, state
                    )
                    SELECT gen_random_uuid(), ?, ? || value::text, 'performance-hash',
                           100, 'INR', 'UPI', 'AUTHORISED'
                    FROM generate_series(1, ?) AS generated(value)
                    """,
                    merchantId,
                    prefix + "-intent-",
                    ENTRY_COUNT
            );
            jdbcTemplate.execute("""
                    CREATE TEMP TABLE ledger_perf_entry_map (
                        entry_id UUID NOT NULL,
                        intent_id UUID NOT NULL
                    ) ON COMMIT DROP
                    """);
            jdbcTemplate.update(
                    """
                    WITH inserted AS (
                        INSERT INTO ledger_entry (
                            id, idempotency_key, content_hash, intent_id, entry_type,
                            currency, line_count, effective_at, created_at
                        )
                        SELECT gen_random_uuid(),
                               ? || payment_intent.id,
                               'performance-content-hash',
                               payment_intent.id,
                               'CAPTURE',
                               'INR',
                               2,
                               NOW(),
                               NOW()
                        FROM payment_intent
                        WHERE payment_intent.merchant_id = ?
                          AND payment_intent.idempotency_key LIKE ? || '%'
                        RETURNING id, intent_id
                    )
                    INSERT INTO ledger_perf_entry_map (entry_id, intent_id)
                    SELECT id, intent_id FROM inserted
                    """,
                    prefix + "-entry-",
                    merchantId,
                    prefix + "-intent-"
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO posting (id, entry_id, line_no, account_id, debit_minor, credit_minor)
                    SELECT gen_random_uuid(), entry_id, 1, ?, 100, 0
                    FROM ledger_perf_entry_map
                    UNION ALL
                    SELECT gen_random_uuid(), entry_id, 2, ?, 0, 100
                    FROM ledger_perf_entry_map
                    """,
                    debitAccountId,
                    creditAccountId
            );
        });
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        Long postingCount = jdbcTemplate.queryForObject(
                """
                SELECT count(*)
                FROM posting
                JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.idempotency_key LIKE ? || '%'
                """,
                Long.class,
                prefix + "-entry-"
        );
        assertThat(postingCount).isEqualTo(300_000L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT balance FROM account_balance WHERE account_id = ?",
                BigDecimal.class,
                debitAccountId
        )).isEqualByComparingTo("15000000");

        Long triggerCount = jdbcTemplate.queryForObject(
                """
                SELECT count(*)
                FROM pg_trigger
                WHERE tgrelid IN ('account'::regclass, 'ledger_entry'::regclass, 'posting'::regclass)
                  AND NOT tgisinternal
                """,
                Long.class
        );
        Long disabledTriggerCount = jdbcTemplate.queryForObject(
                """
                SELECT count(*)
                FROM pg_trigger
                WHERE tgrelid IN ('account'::regclass, 'ledger_entry'::regclass, 'posting'::regclass)
                  AND NOT tgisinternal
                  AND tgenabled <> 'O'
                """,
                Long.class
        );
        assertThat(triggerCount).isPositive();
        assertThat(disabledTriggerCount).isZero();

        UUID sampleIntentId = jdbcTemplate.queryForObject(
                """
                SELECT intent_id FROM ledger_entry
                WHERE idempotency_key LIKE ? || '%'
                ORDER BY idempotency_key
                LIMIT 1
                """,
                UUID.class,
                prefix + "-entry-"
        );
        List<String> balancePlan = jdbcTemplate.query(
                "EXPLAIN (ANALYZE, BUFFERS) SELECT balance FROM account_balance WHERE account_id = ?",
                (resultSet, rowNum) -> resultSet.getString(1),
                debitAccountId
        );
        List<String> entryPlan = jdbcTemplate.query(
                """
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT posting.line_no, account.code, posting.debit_minor, posting.credit_minor
                FROM ledger_entry
                JOIN posting ON posting.entry_id = ledger_entry.id
                JOIN account ON account.id = posting.account_id
                WHERE ledger_entry.intent_id = ?
                ORDER BY posting.line_no
                """,
                (resultSet, rowNum) -> resultSet.getString(1),
                sampleIntentId
        );
        System.out.printf("PERF entries=%d postings=%d elapsed_ms=%d triggers=%d disabled=%d%n",
                ENTRY_COUNT, postingCount, elapsedMillis, triggerCount, disabledTriggerCount);
        System.out.println("EXPLAIN ANALYZE account_balance:");
        balancePlan.forEach(System.out::println);
        System.out.println("EXPLAIN ANALYZE ledger entry detail:");
        entryPlan.forEach(System.out::println);
    }
}
