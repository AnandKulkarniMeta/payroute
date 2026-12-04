-- Add stable per-operation attempt numbers before enforcing the uniqueness rule.
ALTER TABLE payment_attempt
    ADD COLUMN attempt_no INT;

WITH numbered_attempts AS (
    SELECT id,
           ROW_NUMBER() OVER (
               PARTITION BY intent_id, operation
               ORDER BY started_at, id
           )::INT AS attempt_no
    FROM payment_attempt
)
UPDATE payment_attempt attempt
SET attempt_no = numbered_attempts.attempt_no
FROM numbered_attempts
WHERE attempt.id = numbered_attempts.id;

ALTER TABLE payment_attempt
    ALTER COLUMN attempt_no SET NOT NULL;

ALTER TABLE payment_attempt
    ADD CONSTRAINT uq_payment_attempt_intent_operation_no
        UNIQUE (intent_id, operation, attempt_no);

ALTER TABLE payment_attempt
    DROP CONSTRAINT chk_payment_attempt_state;

-- Map the Phase 1 terminal states to their Phase 2 equivalents without losing
-- historical capture attempts or changing the capture uniqueness invariant.
UPDATE payment_attempt
SET state = CASE state
    WHEN 'AUTHORISED' THEN 'SUCCEEDED'
    WHEN 'FAILED' THEN 'REJECTED'
    ELSE state
END;

ALTER TABLE payment_attempt
    ADD CONSTRAINT chk_payment_attempt_state CHECK (state IN (
        'PENDING', 'SUCCEEDED', 'DECLINED', 'REJECTED', 'UNKNOWN', 'CAPTURED'
    ));

CREATE UNIQUE INDEX uq_one_pending_auth_attempt_per_intent
    ON payment_attempt (intent_id)
    WHERE operation = 'AUTH' AND state = 'PENDING';
