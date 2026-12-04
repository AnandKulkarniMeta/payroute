package com.payroute.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record LedgerEntryView(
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
        String reason,
        List<PostingView> postings
) {
    public LedgerEntryView {
        postings = List.copyOf(postings);
    }

    public record PostingView(
            int lineNo,
            String accountCode,
            long debitMinor,
            long creditMinor
    ) {
    }
}
