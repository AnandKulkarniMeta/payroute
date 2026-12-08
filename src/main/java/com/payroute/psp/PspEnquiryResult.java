package com.payroute.psp;

public sealed interface PspEnquiryResult {
    record AuthorizationFound(PspResult result) implements PspEnquiryResult {
    }

    record CaptureFound(CaptureResult result) implements PspEnquiryResult {
    }

    record NotFound() implements PspEnquiryResult {
    }

    record Unavailable(String reason) implements PspEnquiryResult {
    }
}
