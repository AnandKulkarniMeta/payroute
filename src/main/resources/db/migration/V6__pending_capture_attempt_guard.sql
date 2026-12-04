CREATE UNIQUE INDEX uq_one_pending_capture_attempt_per_intent
    ON payment_attempt (intent_id)
    WHERE operation = 'CAPTURE' AND state = 'PENDING';
