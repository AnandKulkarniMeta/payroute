package com.payroute.ledger;

import com.payroute.AbstractPostgresIntegrationTest;
import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class LedgerSchemaIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void balancedEntryCommitsAndBalanceIsDerivedFromPostings() {
        Fixture fixture = fixture();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            insertEntry(fixture, "CAPTURE", 2, null);
            insertPosting(fixture, 1, fixture.debitAccountId(), 1200, 0);
            insertPosting(fixture, 2, fixture.creditAccountId(), 0, 1200);
        });

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE id = ?", Long.class, fixture.entryId()
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT balance FROM account_balance WHERE account_id = ?",
                java.math.BigDecimal.class,
                fixture.debitAccountId()
        )).isEqualByComparingTo("1200");
    }

    @Test
    void unbalancedEntryIsRejectedAtCommit() {
        Fixture fixture = fixture();

        Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {
                    insertEntry(fixture, "CAPTURE", 2, null);
                    insertPosting(fixture, 1, fixture.debitAccountId(), 1200, 0);
                    insertPosting(fixture, 2, fixture.creditAccountId(), 0, 1199);
                }));

        assertFailureContains(failure, "violates balanced and complete postings");
        assertEntryRolledBack(fixture.entryId());
    }

    @Test
    void entryWithNoPostingsIsRejectedAtCommit() {
        Fixture fixture = fixture();

        Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> insertEntry(fixture, "CAPTURE", 2, null)));

        assertFailureContains(failure, "violates balanced and complete postings");
        assertEntryRolledBack(fixture.entryId());
    }

    @Test
    void laterBalancedExtraPostingsAreRejectedAtCommit() {
        Fixture fixture = fixture();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            insertEntry(fixture, "CAPTURE", 2, null);
            insertPosting(fixture, 1, fixture.debitAccountId(), 1200, 0);
            insertPosting(fixture, 2, fixture.creditAccountId(), 0, 1200);
        });

        Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {
                    insertPosting(fixture, 3, fixture.debitAccountId(), 100, 0);
                    insertPosting(fixture, 4, fixture.creditAccountId(), 0, 100);
                }));

        assertFailureContains(failure, "violates balanced and complete postings");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM posting WHERE entry_id = ?", Long.class, fixture.entryId()
        )).isEqualTo(2);
    }

    @Test
    void postingWithMismatchedCurrencyIsRejected() {
        Fixture fixture = fixture();
        UUID usdAccountId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO account (id, code, type, normal_side, currency)
                VALUES (?, ?, 'ASSET', 'DEBIT', 'USD')
                """,
                usdAccountId,
                "ASSET:psp:" + fixture.suffix() + ":USD"
        );

        Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {
                    insertEntry(fixture, "CAPTURE", 2, null);
                    insertPosting(fixture, 1, fixture.debitAccountId(), 1200, 0);
                    insertPosting(fixture, 2, usdAccountId, 0, 1200);
                }));

        assertFailureContains(failure, "does not match ledger entry currency");
        assertEntryRolledBack(fixture.entryId());
    }

    @Test
    void ledgerTablesRejectUpdatesDeletesAndTruncatesAsOwner() {
        Fixture fixture = fixture();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            insertEntry(fixture, "CAPTURE", 2, null);
            insertPosting(fixture, 1, fixture.debitAccountId(), 1200, 0);
            insertPosting(fixture, 2, fixture.creditAccountId(), 0, 1200);
        });

        List<String> triggerProtectedStatements = List.of(
                "UPDATE account SET code = code WHERE id = '" + fixture.debitAccountId() + "'",
                "DELETE FROM account WHERE id = '" + fixture.debitAccountId() + "'",
                "UPDATE ledger_entry SET reason = 'tampered' WHERE id = '" + fixture.entryId() + "'",
                "DELETE FROM ledger_entry WHERE id = '" + fixture.entryId() + "'",
                "UPDATE posting SET debit_minor = debit_minor WHERE entry_id = '" + fixture.entryId() + "'",
                "DELETE FROM posting WHERE entry_id = '" + fixture.entryId() + "'",
                "TRUNCATE posting",
                "TRUNCATE account, ledger_entry, posting",
                "TRUNCATE account CASCADE"
        );
        List<Throwable> triggerFailures = new ArrayList<>();
        for (String statement : triggerProtectedStatements) {
            triggerFailures.add(attemptSql(statement));
        }
        for (int index = 0; index < triggerFailures.size(); index++) {
            assertFailureContains(triggerFailures.get(index), "append-only");
        }
        assertFailureContains(
                triggerFailures.get(6),
                "Table posting is append-only; TRUNCATE is not permitted"
        );
        assertFailureContains(triggerFailures.get(7), "is append-only; TRUNCATE is not permitted");
        assertFailureContains(
                triggerFailures.get(8),
                "Table account is append-only; TRUNCATE is not permitted"
        );

        for (String statement : new String[]{"TRUNCATE account", "TRUNCATE ledger_entry"}) {
            Throwable failure = catchThrowable(() -> ownerJdbcTemplate.execute(statement));
            assertFailureContains(failure, "cannot truncate a table referenced in a foreign key constraint");
        }
    }

    @Test
    void applicationRoleCannotMutateLedgerTables() {
        Fixture fixture = fixture();

        assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
                .isEqualTo("payroute_app");
        for (String statement : List.of(
                "UPDATE account SET code = code WHERE id = '" + fixture.debitAccountId() + "'",
                "DELETE FROM ledger_entry WHERE id = '" + fixture.entryId() + "'",
                "TRUNCATE posting"
        )) {
            Throwable failure = catchThrowable(() -> jdbcTemplate.execute(statement));
            assertFailureContains(failure, "permission denied");
        }
    }

    private Fixture fixture() {
        String suffix = UUID.randomUUID().toString();
        UUID merchantId = seedMerchant(
                "Ledger schema test",
                "ledger-schema-api-key-" + suffix,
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
                "ledger-schema-" + suffix,
                "request-hash-" + suffix
        );
        UUID debitAccountId = UUID.randomUUID();
        UUID creditAccountId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO account (id, code, type, normal_side, currency)
                VALUES (?, ?, 'ASSET', 'DEBIT', 'INR')
                """,
                debitAccountId,
                "ASSET:psp:" + suffix + ":INR"
        );
        jdbcTemplate.update(
                """
                INSERT INTO account (id, code, type, normal_side, currency)
                VALUES (?, ?, 'LIABILITY', 'CREDIT', 'INR')
                """,
                creditAccountId,
                "LIABILITY:merchant:" + suffix + ":INR"
        );
        return new Fixture(suffix, intentId, debitAccountId, creditAccountId, UUID.randomUUID());
    }

    private void insertEntry(Fixture fixture, String type, int lineCount, UUID reversesEntryId) {
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entry (
                    id, idempotency_key, content_hash, intent_id, entry_type,
                    currency, line_count, effective_at, reverses_entry_id
                )
                VALUES (?, ?, ?, ?, ?, 'INR', ?, ?, ?::uuid)
                """,
                fixture.entryId(),
                "ledger-schema-entry-" + fixture.suffix(),
                "content-hash-" + fixture.suffix(),
                fixture.intentId(),
                type,
                lineCount,
                java.sql.Timestamp.from(Instant.now()),
                reversesEntryId
        );
    }

    private void insertPosting(
            Fixture fixture,
            int lineNo,
            UUID accountId,
            long debitMinor,
            long creditMinor
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO posting (id, entry_id, line_no, account_id, debit_minor, credit_minor)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                fixture.entryId(),
                lineNo,
                accountId,
                debitMinor,
                creditMinor
        );
    }

    private void assertEntryRolledBack(UUID entryId) {
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE id = ?", Long.class, entryId
        )).isZero();
    }

    private void assertFailureContains(Throwable failure, String expected) {
        assertThat(failure).isNotNull();
        assertThat(messages(failure)).contains(expected);
    }

    private String messages(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private Throwable attemptSql(String statement) {
        return catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            ownerJdbcTemplate.execute(statement);
            throw new IllegalStateException("SQL unexpectedly succeeded: " + statement);
        }));
    }

    private record Fixture(
            String suffix,
            UUID intentId,
            UUID debitAccountId,
            UUID creditAccountId,
            UUID entryId
    ) {
    }
}
