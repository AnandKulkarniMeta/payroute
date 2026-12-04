package com.payroute.ledger;

import com.payroute.AbstractPostgresIntegrationTest;
import com.payroute.intent.MerchantStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(LedgerServiceIntegrationTest.FixedClockConfiguration.class)
class LedgerServiceIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-01-02T03:04:05Z");

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void postUsesClockForDefaultEffectiveAndCreatedTimestampsAndCreatesAccountsLazily() {
        Fixture fixture = fixture();

        LedgerEntryView entry = inTransaction(() -> ledgerService.post(captureCommand(
                fixture,
                "capture-default-time-" + fixture.suffix(),
                null,
                null
        )));

        assertThat(entry.effectiveAt()).isEqualTo(FIXED_NOW);
        assertThat(entry.createdAt()).isEqualTo(FIXED_NOW);
        assertThat(entry.entryType()).isEqualTo(LedgerEntryType.CAPTURE);
        assertThat(entry.postings()).extracting(LedgerEntryView.PostingView::accountCode)
                .containsExactly(fixture.pspAccountCode(), fixture.merchantAccountCode());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM account WHERE code IN (?, ?)",
                Long.class,
                fixture.pspAccountCode(),
                fixture.merchantAccountCode()
        )).isEqualTo(2);
    }

    @Test
    void backdatedEntryRetryWithDifferentEffectiveTimeReturnsOriginalEntry() {
        Fixture fixture = fixture();
        String idempotencyKey = "capture-backdate-" + fixture.suffix();
        Instant firstEffectiveAt = FIXED_NOW.minusSeconds(3600);

        LedgerEntryView original = inTransaction(() -> ledgerService.post(
                captureCommand(fixture, idempotencyKey, firstEffectiveAt, null)
        ));
        LedgerEntryView retry = inTransaction(() -> ledgerService.post(
                captureCommand(fixture, idempotencyKey, FIXED_NOW.minusSeconds(1800), null)
        ));

        assertThat(retry.id()).isEqualTo(original.id());
        assertThat(retry.effectiveAt()).isEqualTo(firstEffectiveAt);
        assertThat(retry.createdAt()).isEqualTo(FIXED_NOW);
        assertThat(retry.contentHash()).isEqualTo(original.contentHash());
    }

    @Test
    void futureEffectiveTimeIsRejectedBeforeWriting() {
        Fixture fixture = fixture();
        PostEntryCommand command = captureCommand(
                fixture,
                "capture-future-" + fixture.suffix(),
                FIXED_NOW.plusSeconds(1),
                null
        );

        assertThatThrownBy(() -> inTransaction(() -> ledgerService.post(command)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be in the future");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE idempotency_key = ?",
                Long.class,
                command.idempotencyKey()
        )).isZero();
    }

    @Test
    void sameIdempotencyKeyWithDifferentContentConflicts() {
        Fixture fixture = fixture();
        String key = "capture-conflict-" + fixture.suffix();
        PostEntryCommand originalCommand = captureCommand(fixture, key, null, null);
        inTransaction(() -> ledgerService.post(originalCommand));

        PostEntryCommand changedCommand = new PostEntryCommand(
                key,
                fixture.intentId(),
                LedgerEntryType.CAPTURE,
                "INR",
                null,
                "different reason",
                null,
                originalCommand.lines()
        );

        assertThatThrownBy(() -> inTransaction(() -> ledgerService.post(changedCommand)))
                .isInstanceOf(LedgerConflictException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE idempotency_key = ?",
                Long.class,
                key
        )).isEqualTo(1);
    }

    @Test
    void reversalMirrorsOriginalPostingsAndRetryReturnsOriginalTimestamp() {
        Fixture fixture = fixture();
        LedgerEntryView capture = inTransaction(() -> ledgerService.post(
                captureCommand(fixture, "capture-reverse-" + fixture.suffix(), null, null)
        ));
        String reversalKey = "reversal-" + fixture.suffix();
        Instant reversalEffectiveAt = FIXED_NOW.minusSeconds(600);

        LedgerEntryView reversal = inTransaction(() -> ledgerService.reverse(
                capture.id(),
                reversalKey,
                "capture reversed",
                reversalEffectiveAt
        ));
        LedgerEntryView retry = inTransaction(() -> ledgerService.reverse(
                capture.id(),
                reversalKey,
                "capture reversed",
                FIXED_NOW.minusSeconds(300)
        ));

        assertThat(reversal.entryType()).isEqualTo(LedgerEntryType.REVERSAL);
        assertThat(reversal.reversesEntryId()).isEqualTo(capture.id());
        assertThat(reversal.effectiveAt()).isEqualTo(reversalEffectiveAt);
        assertThat(retry.id()).isEqualTo(reversal.id());
        assertThat(retry.effectiveAt()).isEqualTo(reversalEffectiveAt);
        assertThat(reversal.postings())
                .extracting(LedgerEntryView.PostingView::debitMinor, LedgerEntryView.PostingView::creditMinor)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(0L, 1200L),
                        org.assertj.core.groups.Tuple.tuple(1200L, 0L)
                );
    }

    @Test
    void overflowingTotalsAreRejectedBeforeAccountCreation() {
        Fixture fixture = fixture();
        PostEntryCommand command = new PostEntryCommand(
                "capture-overflow-" + fixture.suffix(),
                fixture.intentId(),
                LedgerEntryType.CAPTURE,
                "INR",
                null,
                null,
                null,
                List.of(
                        new PostEntryCommand.Line(fixture.pspAccountCode(), LedgerSide.DEBIT, Long.MAX_VALUE),
                        new PostEntryCommand.Line(fixture.pspAccountCode(), LedgerSide.DEBIT, 1),
                        new PostEntryCommand.Line(fixture.merchantAccountCode(), LedgerSide.CREDIT, Long.MAX_VALUE)
                )
        );

        assertThatThrownBy(() -> inTransaction(() -> ledgerService.post(command)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("BIGINT range");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM account WHERE code IN (?, ?)",
                Long.class,
                fixture.pspAccountCode(),
                fixture.merchantAccountCode()
        )).isZero();
    }

    @Test
    void unbalancedLinesAreRejectedBeforeAccountCreation() {
        Fixture fixture = fixture();
        PostEntryCommand command = new PostEntryCommand(
                "capture-unbalanced-" + fixture.suffix(),
                fixture.intentId(),
                LedgerEntryType.CAPTURE,
                "INR",
                null,
                null,
                null,
                List.of(
                        new PostEntryCommand.Line(fixture.pspAccountCode(), LedgerSide.DEBIT, 1200),
                        new PostEntryCommand.Line(fixture.merchantAccountCode(), LedgerSide.CREDIT, 1199)
                )
        );

        assertThatThrownBy(() -> inTransaction(() -> ledgerService.post(command)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not balanced");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM account WHERE code IN (?, ?)",
                Long.class,
                fixture.pspAccountCode(),
                fixture.merchantAccountCode()
        )).isZero();
    }

    @Test
    void postingRequiresAnExistingTransaction() {
        Fixture fixture = fixture();

        assertThatThrownBy(() -> ledgerService.post(captureCommand(
                fixture,
                "capture-mandatory-" + fixture.suffix(),
                null,
                null
        ))).isInstanceOf(IllegalTransactionStateException.class);
    }

    private Fixture fixture() {
        String suffix = UUID.randomUUID().toString();
        UUID merchantId = seedMerchant(
                "Ledger service test",
                "ledger-service-api-key-" + suffix,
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
                "ledger-service-intent-" + suffix,
                "request-hash-" + suffix
        );
        return new Fixture(
                suffix,
                intentId,
                "PSP_RECEIVABLE:simpsp-" + suffix + ":INR",
                "MERCHANT_PAYABLE:" + merchantId + ":INR"
        );
    }

    private PostEntryCommand captureCommand(
            Fixture fixture,
            String idempotencyKey,
            Instant effectiveAt,
            String reason
    ) {
        return new PostEntryCommand(
                idempotencyKey,
                fixture.intentId(),
                LedgerEntryType.CAPTURE,
                "INR",
                effectiveAt,
                reason,
                null,
                List.of(
                        new PostEntryCommand.Line(fixture.pspAccountCode(), LedgerSide.DEBIT, 1200),
                        new PostEntryCommand.Line(fixture.merchantAccountCode(), LedgerSide.CREDIT, 1200)
                )
        );
    }

    private LedgerEntryView inTransaction(java.util.function.Supplier<LedgerEntryView> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfiguration {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    private record Fixture(
            String suffix,
            UUID intentId,
            String pspAccountCode,
            String merchantAccountCode
    ) {
    }
}
