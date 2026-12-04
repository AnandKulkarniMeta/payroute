package com.payroute.ledger;

import com.payroute.common.RequestHasher;
import com.payroute.common.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);
    private static final String ACCOUNT_CODE_PATTERN = "^[A-Z_]+(:[A-Za-z0-9_.-]+)+$";

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public LedgerService(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerEntryView post(PostEntryCommand command) {
        return persist(command);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerEntryView reverse(UUID originalEntryId, String idempotencyKey, String reason) {
        return reverseInternal(originalEntryId, idempotencyKey, reason, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerEntryView reverse(
            UUID originalEntryId,
            String idempotencyKey,
            String reason,
            Instant effectiveAt
    ) {
        return reverseInternal(originalEntryId, idempotencyKey, reason, effectiveAt);
    }

    private LedgerEntryView reverseInternal(
            UUID originalEntryId,
            String idempotencyKey,
            String reason,
            Instant effectiveAt
    ) {
        LedgerEntryView original = findEntry(originalEntryId);
        if (original.entryType() != LedgerEntryType.CAPTURE) {
            throw new IllegalArgumentException("Only a CAPTURE ledger entry can be reversed");
        }

        List<PostEntryCommand.Line> mirrorLines = original.postings().stream()
                .map(posting -> new PostEntryCommand.Line(
                        posting.accountCode(),
                        posting.debitMinor() > 0 ? LedgerSide.CREDIT : LedgerSide.DEBIT,
                        Math.max(posting.debitMinor(), posting.creditMinor())
                ))
                .toList();
        return persist(new PostEntryCommand(
                idempotencyKey,
                original.intentId(),
                LedgerEntryType.REVERSAL,
                original.currency(),
                effectiveAt,
                reason,
                original.id(),
                mirrorLines
        ));
    }

    private LedgerEntryView persist(PostEntryCommand command) {
        ValidatedCommand validated = validate(command);
        LedgerEntryView existing = findIdempotentResult(command.idempotencyKey(), validated.contentHash());
        if (existing != null) {
            logPost(existing);
            return existing;
        }

        Map<String, UUID> accounts = ensureAccounts(validated.lines());
        UUID entryId = UUID.randomUUID();
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO ledger_entry (
                    id, idempotency_key, content_hash, intent_id, entry_type, currency,
                    line_count, effective_at, created_at, reverses_entry_id, reason
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::uuid, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """,
                entryId,
                command.idempotencyKey(),
                validated.contentHash(),
                command.intentId(),
                command.entryType().name(),
                command.currency(),
                validated.lines().size(),
                Timestamp.from(validated.effectiveAt()),
                Timestamp.from(validated.createdAt()),
                command.reversesEntryId(),
                command.reason()
        );

        if (inserted == 0) {
            LedgerEntryView winner = findIdempotentResult(command.idempotencyKey(), validated.contentHash());
            if (winner == null) {
                throw new IllegalStateException("Ledger idempotency conflict disappeared before it could be read");
            }
            logPost(winner);
            return winner;
        }

        insertPostings(entryId, validated.lines(), accounts);
        LedgerEntryView posted = loadEntry(entryId);
        logPost(posted);
        return posted;
    }

    private ValidatedCommand validate(PostEntryCommand command) {
        if (command == null
                || command.idempotencyKey() == null
                || command.idempotencyKey().isBlank()
                || command.intentId() == null
                || command.entryType() == null
                || command.lines() == null
                || command.lines().size() < 2) {
            throw new IllegalArgumentException("Ledger command requires a key, intent, entry type, and at least two lines");
        }
        if (command.currency() == null || !command.currency().matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Ledger currency must be a three-letter uppercase code");
        }
        boolean reversal = command.entryType() == LedgerEntryType.REVERSAL;
        if (reversal != (command.reversesEntryId() != null)) {
            throw new IllegalArgumentException("REVERSAL entries require reversesEntryId; CAPTURE entries must not set it");
        }

        Instant createdAt = clock.instant();
        Instant effectiveAt = command.effectiveAt() == null ? createdAt : command.effectiveAt();
        if (effectiveAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("Ledger effectiveAt cannot be in the future");
        }

        List<ValidatedLine> validatedLines = new ArrayList<>(command.lines().size());
        long debitTotal = 0;
        long creditTotal = 0;
        for (PostEntryCommand.Line line : command.lines()) {
            if (line == null || line.accountCode() == null || line.side() == null || line.amountMinor() <= 0) {
                throw new IllegalArgumentException("Ledger posting lines require an account, side, and positive amount");
            }
            AccountSpec accountSpec = accountSpec(line.accountCode(), command.currency());
            validatedLines.add(new ValidatedLine(line.accountCode(), line.side(), line.amountMinor(), accountSpec));
            try {
                if (line.side() == LedgerSide.DEBIT) {
                    debitTotal = Math.addExact(debitTotal, line.amountMinor());
                } else {
                    creditTotal = Math.addExact(creditTotal, line.amountMinor());
                }
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("Ledger debit or credit total exceeds BIGINT range", exception);
            }
        }
        if (debitTotal != creditTotal) {
            throw new IllegalArgumentException("Ledger postings are not balanced");
        }

        String contentHash = contentHash(command);
        return new ValidatedCommand(contentHash, effectiveAt, createdAt, List.copyOf(validatedLines));
    }

    private AccountSpec accountSpec(String code, String commandCurrency) {
        if (!code.matches(ACCOUNT_CODE_PATTERN)) {
            throw new IllegalArgumentException("Invalid ledger account code: " + code);
        }
        String[] parts = code.split(":", -1);
        if (parts.length != 3 || !parts[2].equals(commandCurrency)) {
            throw new IllegalArgumentException("Ledger account currency must match entry currency: " + code);
        }
        return switch (parts[0]) {
            case "PSP_RECEIVABLE" -> new AccountSpec("ASSET", "DEBIT", commandCurrency);
            case "MERCHANT_PAYABLE" -> new AccountSpec("LIABILITY", "CREDIT", commandCurrency);
            default -> throw new IllegalArgumentException("Unsupported ledger account code: " + code);
        };
    }

    private String contentHash(PostEntryCommand command) {
        StringBuilder canonical = new StringBuilder();
        appendField(canonical, command.idempotencyKey());
        appendField(canonical, command.intentId().toString());
        appendField(canonical, command.entryType().name());
        appendField(canonical, command.currency());
        appendField(canonical, command.reason());
        appendField(canonical, command.reversesEntryId() == null
                ? null
                : command.reversesEntryId().toString());
        canonical.append(command.lines().size()).append(':');
        for (PostEntryCommand.Line line : command.lines()) {
            appendField(canonical, line.accountCode());
            appendField(canonical, line.side().name());
            appendField(canonical, Long.toString(line.amountMinor()));
        }
        return RequestHasher.sha256Hex(canonical.toString());
    }

    private void appendField(StringBuilder canonical, String value) {
        if (value == null) {
            canonical.append("-1:");
        } else {
            canonical.append(value.length()).append(':').append(value);
        }
        canonical.append(';');
    }

    private Map<String, UUID> ensureAccounts(List<ValidatedLine> lines) {
        Map<String, UUID> accountIds = new LinkedHashMap<>();
        for (ValidatedLine line : lines) {
            String code = line.accountCode();
            if (accountIds.containsKey(code)) {
                continue;
            }
            AccountSpec spec = line.accountSpec();
            jdbcTemplate.update(
                    """
                    INSERT INTO account (id, code, type, normal_side, currency)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (code) DO NOTHING
                    """,
                    UUID.randomUUID(),
                    code,
                    spec.type(),
                    spec.normalSide(),
                    spec.currency()
            );
            AccountRow row = jdbcTemplate.queryForObject(
                    "SELECT id, type, normal_side, currency FROM account WHERE code = ?",
                    ACCOUNT_ROW_MAPPER,
                    code
            );
            if (row == null
                    || !row.type().equals(spec.type())
                    || !row.normalSide().equals(spec.normalSide())
                    || !row.currency().trim().equals(spec.currency())) {
                throw new IllegalStateException("Ledger account metadata does not match chart code: " + code);
            }
            accountIds.put(code, row.id());
        }
        return accountIds;
    }

    private void insertPostings(UUID entryId, List<ValidatedLine> lines, Map<String, UUID> accountIds) {
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO posting (id, entry_id, line_no, account_id, debit_minor, credit_minor)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(java.sql.PreparedStatement statement, int lineNo)
                            throws java.sql.SQLException {
                        ValidatedLine line = lines.get(lineNo);
                        statement.setObject(1, UUID.randomUUID());
                        statement.setObject(2, entryId);
                        statement.setInt(3, lineNo + 1);
                        statement.setObject(4, accountIds.get(line.accountCode()));
                        statement.setLong(5, line.side() == LedgerSide.DEBIT ? line.amountMinor() : 0L);
                        statement.setLong(6, line.side() == LedgerSide.CREDIT ? line.amountMinor() : 0L);
                    }

                    @Override
                    public int getBatchSize() {
                        return lines.size();
                    }
                }
        );
    }

    private LedgerEntryView findIdempotentResult(String idempotencyKey, String contentHash) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM ledger_entry WHERE idempotency_key = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                idempotencyKey
        );
        if (ids.isEmpty()) {
            return null;
        }
        LedgerEntryView existing = loadEntry(ids.get(0));
        if (!existing.contentHash().equals(contentHash)) {
            throw new LedgerConflictException("Idempotency key was already used with different ledger content");
        }
        return existing;
    }

    private LedgerEntryView findEntry(UUID id) {
        try {
            return loadEntry(id);
        } catch (EmptyResultDataAccessException exception) {
            throw new ResourceNotFoundException("ledger_entry_not_found", "Ledger entry not found");
        }
    }

    private LedgerEntryView loadEntry(UUID id) {
        LedgerRow entry = jdbcTemplate.queryForObject(
                """
                SELECT id, idempotency_key, content_hash, intent_id, entry_type, currency,
                       line_count, effective_at, created_at, reverses_entry_id, reason
                FROM ledger_entry
                WHERE id = ?
                """,
                LEDGER_ROW_MAPPER,
                id
        );
        if (entry == null) {
            throw new IllegalStateException("Ledger entry query returned no row");
        }
        List<LedgerEntryView.PostingView> postings = jdbcTemplate.query(
                """
                SELECT posting.line_no, account.code, posting.debit_minor, posting.credit_minor
                FROM posting
                JOIN account ON account.id = posting.account_id
                WHERE posting.entry_id = ?
                ORDER BY posting.line_no
                """,
                (resultSet, rowNum) -> new LedgerEntryView.PostingView(
                        resultSet.getInt("line_no"),
                        resultSet.getString("code"),
                        resultSet.getLong("debit_minor"),
                        resultSet.getLong("credit_minor")
                ),
                id
        );
        return new LedgerEntryView(
                entry.id(),
                entry.idempotencyKey(),
                entry.contentHash(),
                entry.intentId(),
                entry.entryType(),
                entry.currency().trim(),
                entry.lineCount(),
                entry.effectiveAt(),
                entry.createdAt(),
                entry.reversesEntryId(),
                entry.reason(),
                postings
        );
    }

    private void logPost(LedgerEntryView entry) {
        log.info("Ledger post prepared entryId={} intentId={} type={} lineCount={}",
                entry.id(), entry.intentId(), entry.entryType(), entry.lineCount());
    }

    private static final RowMapper<AccountRow> ACCOUNT_ROW_MAPPER = (resultSet, rowNum) -> new AccountRow(
            resultSet.getObject("id", UUID.class),
            resultSet.getString("type"),
            resultSet.getString("normal_side"),
            resultSet.getString("currency")
    );

    private static final RowMapper<LedgerRow> LEDGER_ROW_MAPPER = (resultSet, rowNum) -> new LedgerRow(
            resultSet.getObject("id", UUID.class),
            resultSet.getString("idempotency_key"),
            resultSet.getString("content_hash"),
            resultSet.getObject("intent_id", UUID.class),
            LedgerEntryType.valueOf(resultSet.getString("entry_type")),
            resultSet.getString("currency"),
            resultSet.getInt("line_count"),
            resultSet.getTimestamp("effective_at").toInstant(),
            resultSet.getTimestamp("created_at").toInstant(),
            resultSet.getObject("reverses_entry_id", UUID.class),
            resultSet.getString("reason")
    );

    private record AccountSpec(String type, String normalSide, String currency) {
    }

    private record AccountRow(UUID id, String type, String normalSide, String currency) {
    }

    private record ValidatedLine(
            String accountCode,
            LedgerSide side,
            long amountMinor,
            AccountSpec accountSpec
    ) {
    }

    private record ValidatedCommand(
            String contentHash,
            Instant effectiveAt,
            Instant createdAt,
            List<ValidatedLine> lines
    ) {
    }

    private record LedgerRow(
            UUID id,
            String idempotencyKey,
            String contentHash,
            UUID intentId,
            LedgerEntryType entryType,
            String currency,
            int lineCount,
            Instant effectiveAt,
            Instant createdAt,
            UUID reversesEntryId,
            String reason
    ) {
    }
}
