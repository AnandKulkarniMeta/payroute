ALTER TABLE payment_attempt
    ADD COLUMN resolution_count INT NOT NULL DEFAULT 0,
    ADD COLUMN next_resolution_at TIMESTAMPTZ NULL,
    ADD COLUMN lease_until TIMESTAMPTZ NULL,
    ADD COLUMN last_resolution_at TIMESTAMPTZ NULL,
    ADD CONSTRAINT chk_payment_attempt_resolution_count CHECK (resolution_count >= 0);

CREATE INDEX idx_payment_attempt_resolution_due
    ON payment_attempt (next_resolution_at, started_at)
    WHERE state IN ('PENDING', 'UNKNOWN');
