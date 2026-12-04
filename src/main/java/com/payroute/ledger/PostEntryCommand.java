package com.payroute.ledger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public record PostEntryCommand(
        String idempotencyKey,
        UUID intentId,
        LedgerEntryType entryType,
        String currency,
        Instant effectiveAt,
        String reason,
        UUID reversesEntryId,
        List<Line> lines
) {
    public PostEntryCommand {
        lines = lines == null ? null : Collections.unmodifiableList(new ArrayList<>(lines));
    }

    public record Line(String accountCode, LedgerSide side, long amountMinor) {
    }
}
