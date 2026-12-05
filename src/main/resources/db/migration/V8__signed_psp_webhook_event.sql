CREATE TABLE psp_webhook_event (
    id                  UUID        PRIMARY KEY,
    psp                 TEXT        NOT NULL,
    event_id            TEXT        NOT NULL,
    event_type          TEXT        NOT NULL,
    payload             JSONB       NOT NULL,
    signature_timestamp TIMESTAMPTZ NOT NULL,
    event_created_at    TIMESTAMPTZ NULL,
    received_at         TIMESTAMPTZ NOT NULL,
    processed_at        TIMESTAMPTZ NOT NULL,
    processing_outcome  TEXT        NOT NULL,
    intent_id           UUID        NULL REFERENCES payment_intent (id),
    attempt_id          UUID        NULL REFERENCES payment_attempt (id),
    details             TEXT        NULL,
    CONSTRAINT uq_psp_webhook_event_psp_event UNIQUE (psp, event_id),
    CONSTRAINT chk_psp_webhook_event_processing_outcome CHECK (
        processing_outcome IN (
            'APPLIED',
            'ALREADY_APPLIED',
            'IGNORED_INFORMATIONAL',
            'UNMATCHED',
            'MISMATCH',
            'CONFLICT'
        )
    )
);

CREATE INDEX idx_psp_webhook_event_intent
    ON psp_webhook_event (intent_id);
CREATE INDEX idx_psp_webhook_event_outcome_received
    ON psp_webhook_event (processing_outcome, received_at);

CREATE TRIGGER trg_psp_webhook_event_append_only
    BEFORE UPDATE OR DELETE ON psp_webhook_event
    FOR EACH ROW
    EXECUTE FUNCTION fn_reject_append_only_mutation();

REVOKE ALL ON psp_webhook_event FROM PUBLIC, payroute_app;
GRANT SELECT, INSERT ON psp_webhook_event TO payroute_app;
