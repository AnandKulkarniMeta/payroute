package com.payroute.psp;

import java.util.Objects;

public sealed interface CaptureResult
        permits CaptureResult.Captured, CaptureResult.Declined,
        CaptureResult.RejectedBeforeSend, CaptureResult.Unknown {

    record Captured(String pspCaptureRef) implements CaptureResult {
        public Captured {
            Objects.requireNonNull(pspCaptureRef, "pspCaptureRef");
        }
    }

    record Declined(String code) implements CaptureResult {
        public Declined {
            Objects.requireNonNull(code, "code");
        }
    }

    record RejectedBeforeSend(String reason) implements CaptureResult {
        public RejectedBeforeSend {
            Objects.requireNonNull(reason, "reason");
        }
    }

    record Unknown(String reason) implements CaptureResult {
        public Unknown {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
