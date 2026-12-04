package com.payroute.psp;

import java.util.Objects;

public sealed interface PspResult
        permits PspResult.Approved, PspResult.Declined, PspResult.RejectedBeforeSend, PspResult.Unknown {

    record Approved(String pspRef) implements PspResult {
        public Approved {
            Objects.requireNonNull(pspRef, "pspRef");
        }
    }

    record Declined(String code) implements PspResult {
        public Declined {
            Objects.requireNonNull(code, "code");
        }
    }

    record RejectedBeforeSend(String reason) implements PspResult {
        public RejectedBeforeSend {
            Objects.requireNonNull(reason, "reason");
        }
    }

    record Unknown(String reason) implements PspResult {
        public Unknown {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
