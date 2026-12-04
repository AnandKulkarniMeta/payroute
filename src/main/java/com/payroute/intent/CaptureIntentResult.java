package com.payroute.intent;

import com.payroute.intent.IntentModels.PaymentIntentView;

public record CaptureIntentResult(int httpStatus, PaymentIntentView body) {
}
