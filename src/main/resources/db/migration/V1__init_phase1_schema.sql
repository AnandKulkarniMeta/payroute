-- Phase 1 schema: merchant, payment_intent, payment_attempt, state_transition, idempotency_record, routing_rule.
-- All monetary amounts are stored strictly as BIGINT minor units (never floating point).

CREATE TABLE merchant (
    id            UUID PRIMARY KEY,
    name          TEXT        NOT NULL,
    api_key_hash  TEXT        NOT NULL,
    status        TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_merchant_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE UNIQUE INDEX uq_merchant_api_key_hash ON merchant (api_key_hash);

CREATE TABLE payment_intent (
    id                    UUID        PRIMARY KEY,
    merchant_id           UUID        NOT NULL REFERENCES merchant (id),
    idempotency_key       TEXT        NOT NULL,
    request_hash          TEXT        NOT NULL,
    amount_minor          BIGINT      NOT NULL,
    currency              VARCHAR(3)  NOT NULL,
    payment_method        TEXT        NOT NULL,
    bank_code             TEXT        NULL,
    state                 TEXT        NOT NULL,
    version               BIGINT      NOT NULL DEFAULT 0,
    captured_attempt_id   UUID        NULL,
    refunded_amount_minor BIGINT      NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_payment_intent_merchant_idempotency UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT chk_payment_intent_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT chk_payment_intent_currency_len CHECK (char_length(currency) = 3),
    CONSTRAINT chk_payment_intent_state CHECK (state IN (
        'CREATED', 'ROUTED', 'AUTH_PENDING', 'AUTHORISED',
        'CAPTURE_PENDING', 'CAPTURED', 'FAILED', 'CANCELLED',
        'UNKNOWN', 'MANUAL_REVIEW'
    )),
    -- Refunded minor units can never exceed the captured amount (and cannot be > 0 before CAPTURED).
    CONSTRAINT chk_payment_intent_refunded_bounds CHECK (
        refunded_amount_minor >= 0
        AND refunded_amount_minor <= amount_minor
        AND (refunded_amount_minor = 0 OR state = 'CAPTURED')
    )
);

CREATE INDEX idx_payment_intent_state_updated ON payment_intent (state, updated_at);
CREATE INDEX idx_payment_intent_merchant ON payment_intent (merchant_id, created_at DESC);

CREATE TABLE payment_attempt (
    id                  UUID        PRIMARY KEY,
    intent_id           UUID        NOT NULL REFERENCES payment_intent (id),
    psp                 TEXT        NOT NULL,
    psp_idempotency_key TEXT        NOT NULL,
    psp_ref             TEXT        NULL,
    operation           TEXT        NOT NULL,
    state               TEXT        NOT NULL,
    request_hash        TEXT        NOT NULL,
    started_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at         TIMESTAMPTZ NULL,
    outcome             TEXT        NULL,
    error_code          TEXT        NULL,
    CONSTRAINT uq_payment_attempt_psp_idempotency_key UNIQUE (psp_idempotency_key),
    CONSTRAINT chk_payment_attempt_operation CHECK (operation IN ('AUTH', 'CAPTURE')),
    CONSTRAINT chk_payment_attempt_state CHECK (state IN ('PENDING', 'AUTHORISED', 'CAPTURED', 'FAILED', 'UNKNOWN'))
);

-- Core DB invariant: at most one CAPTURED attempt can ever exist for any payment_intent.
CREATE UNIQUE INDEX uq_one_captured_attempt_per_intent
    ON payment_attempt (intent_id)
    WHERE state = 'CAPTURED';

CREATE INDEX idx_payment_attempt_intent ON payment_attempt (intent_id, started_at);
CREATE INDEX idx_payment_attempt_psp_ref ON payment_attempt (psp, psp_ref);

ALTER TABLE payment_intent
    ADD CONSTRAINT fk_payment_intent_captured_attempt
        FOREIGN KEY (captured_attempt_id) REFERENCES payment_attempt (id);

CREATE TABLE state_transition (
    id         UUID        PRIMARY KEY,
    intent_id  UUID        NOT NULL REFERENCES payment_intent (id),
    from_state TEXT        NULL,
    to_state   TEXT        NOT NULL,
    cause      TEXT        NOT NULL,
    actor      TEXT        NOT NULL,
    at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_state_transition_from CHECK (from_state IS NULL OR from_state IN (
        'CREATED', 'ROUTED', 'AUTH_PENDING', 'AUTHORISED',
        'CAPTURE_PENDING', 'CAPTURED', 'FAILED', 'CANCELLED',
        'UNKNOWN', 'MANUAL_REVIEW'
    )),
    CONSTRAINT chk_state_transition_to CHECK (to_state IN (
        'CREATED', 'ROUTED', 'AUTH_PENDING', 'AUTHORISED',
        'CAPTURE_PENDING', 'CAPTURED', 'FAILED', 'CANCELLED',
        'UNKNOWN', 'MANUAL_REVIEW'
    ))
);

CREATE INDEX idx_state_transition_intent_at ON state_transition (intent_id, at, id);

CREATE OR REPLACE FUNCTION fn_reject_append_only_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Table % is append-only; % is not permitted', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_state_transition_append_only
    BEFORE UPDATE OR DELETE ON state_transition
    FOR EACH ROW
    EXECUTE FUNCTION fn_reject_append_only_mutation();

CREATE TABLE idempotency_record (
    merchant_id     UUID        NOT NULL REFERENCES merchant (id),
    endpoint        TEXT        NOT NULL,
    key             TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    response_status INT         NOT NULL,
    response_body   JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, endpoint, key)
);

CREATE TABLE routing_rule (
    id         UUID        PRIMARY KEY,
    priority   INT         NOT NULL,
    match      JSONB       NOT NULL,
    psp_order  TEXT[]      NOT NULL,
    active     BOOLEAN     NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_routing_rule_psp_order_nonempty CHECK (cardinality(psp_order) > 0)
);

CREATE INDEX idx_routing_rule_active_priority ON routing_rule (active, priority);
