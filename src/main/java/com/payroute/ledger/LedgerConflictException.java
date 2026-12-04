package com.payroute.ledger;

import com.payroute.common.ConflictException;

public class LedgerConflictException extends ConflictException {
    public LedgerConflictException(String message) {
        super("ledger_idempotency_conflict", message);
    }
}
