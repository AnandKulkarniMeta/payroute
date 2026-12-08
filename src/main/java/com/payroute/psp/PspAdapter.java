package com.payroute.psp;

public interface PspAdapter {
    String pspCode();

    PspResult authorise(AuthRequest request, String idempotencyKey);

    CaptureResult capture(CaptureRequest request);

    default PspEnquiryResult enquireAuthorization(String idempotencyKey) {
        return new PspEnquiryResult.Unavailable("status_enquiry_not_supported");
    }

    default PspEnquiryResult enquireCapture(String idempotencyKey) {
        return new PspEnquiryResult.Unavailable("status_enquiry_not_supported");
    }
}
