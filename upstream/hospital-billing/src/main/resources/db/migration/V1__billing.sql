-- City Hospital Billing. This database belongs to the hospital, not to HPG.

-- A patient bill. bill_no is what HPG calls merchantReference.
CREATE SEQUENCE bill_no_seq START 1001;

CREATE TABLE bills (
    id                   UUID PRIMARY KEY,
    bill_no              VARCHAR(32)   NOT NULL UNIQUE,
    patient_name         VARCHAR(100)  NOT NULL,
    patient_email        VARCHAR(254),
    patient_phone        VARCHAR(20),
    description          VARCHAR(255)  NOT NULL,
    amount               NUMERIC(12,2) NOT NULL CHECK (amount > 0),
    currency             CHAR(3)       NOT NULL DEFAULT 'INR',
    status               VARCHAR(30)   NOT NULL,
    hpg_payment_id       UUID UNIQUE,                 -- HPG's id, known once HPG accepted the request
    hpg_payment_status   VARCHAR(30),                 -- HPG's own status, as last seen
    checkout_url         TEXT,
    last_payment_sequence BIGINT,                     -- highest webhook "sequence" applied (ignore older ones)
    refunded_amount      NUMERIC(12,2) NOT NULL DEFAULT 0,
    paid_at              TIMESTAMPTZ,
    last_synced_at       TIMESTAMPTZ,                 -- last time we asked HPG (polling / reconciliation)
    created_at           TIMESTAMPTZ   NOT NULL,
    updated_at           TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_bills_status ON bills (status, updated_at);

-- Every status change of a bill and who caused it (USER, HPG_RESPONSE, WEBHOOK, POLL, RECONCILIATION).
CREATE TABLE bill_history (
    id          BIGSERIAL PRIMARY KEY,
    bill_id     UUID        NOT NULL REFERENCES bills (id),
    at          TIMESTAMPTZ NOT NULL,
    from_status VARCHAR(30),
    to_status   VARCHAR(30) NOT NULL,
    source      VARCHAR(20) NOT NULL,
    note        TEXT
);
CREATE INDEX ix_bill_history_bill ON bill_history (bill_id, id);

CREATE TABLE refunds (
    id              UUID PRIMARY KEY,                 -- our refund id
    bill_id         UUID          NOT NULL REFERENCES bills (id),
    amount          NUMERIC(12,2) NOT NULL CHECK (amount > 0),
    reason          VARCHAR(255)  NOT NULL,
    status          VARCHAR(20)   NOT NULL,           -- REQUESTED, PROCESSING, COMPLETED, FAILED
    hpg_refund_id   UUID UNIQUE,
    hpg_status      VARCHAR(30),
    last_sequence   BIGINT,
    failure         TEXT,
    created_at      TIMESTAMPTZ   NOT NULL,
    updated_at      TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_refunds_bill ON refunds (bill_id);

-- Outbox of calls to HPG. The row (and its Idempotency-Key) is written in the SAME transaction as the
-- bill or refund, so a request is never lost and every retry reuses the same key.
CREATE TABLE hpg_requests (
    id               UUID PRIMARY KEY,
    bill_id          UUID         NOT NULL REFERENCES bills (id),
    refund_id        UUID REFERENCES refunds (id),
    operation        VARCHAR(20)  NOT NULL CHECK (operation IN ('CREATE_PAYMENT', 'CREATE_REFUND')),
    idempotency_key  VARCHAR(64)  NOT NULL UNIQUE,
    request_body     TEXT         NOT NULL,
    status           VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    attempts         INT          NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ  NOT NULL,
    lease_until      TIMESTAMPTZ,                     -- a dispatcher is working on it until then
    last_http_status INT,
    last_error_code  VARCHAR(60),
    last_error       TEXT,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    completed_at     TIMESTAMPTZ
);
CREATE INDEX ix_hpg_requests_due ON hpg_requests (next_attempt_at) WHERE status = 'PENDING';

-- One row per HTTP call actually made (or refused by the circuit breaker), for the UI and debugging.
CREATE TABLE hpg_request_attempts (
    id            BIGSERIAL PRIMARY KEY,
    request_id    UUID         NOT NULL REFERENCES hpg_requests (id),
    attempt_no    INT          NOT NULL,
    sent_key      VARCHAR(64),
    started_at    TIMESTAMPTZ  NOT NULL,
    duration_ms   BIGINT       NOT NULL,
    http_status   INT,
    outcome       VARCHAR(20)  NOT NULL,
    replayed      BOOLEAN      NOT NULL DEFAULT FALSE,
    fault         VARCHAR(40),
    detail        TEXT
);
CREATE INDEX ix_attempts_request ON hpg_request_attempts (request_id, id);

-- Webhook de-duplication: an event id is processed once, whatever HPG retries.
CREATE TABLE processed_webhook_events (
    event_id     VARCHAR(64) PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL
);

-- Every webhook delivery, accepted or not (the hospital's view of what HPG sent).
CREATE TABLE webhook_deliveries (
    id          BIGSERIAL PRIMARY KEY,
    received_at TIMESTAMPTZ NOT NULL,
    event_id    VARCHAR(64),
    event_type  VARCHAR(60),
    result      VARCHAR(30) NOT NULL,
    http_status INT         NOT NULL,
    detail      TEXT,
    body        TEXT
);

-- The connection to HPG (one row). Secrets are AES-GCM encrypted with the billing system's own key.
CREATE TABLE hpg_connection (
    id                 SMALLINT PRIMARY KEY CHECK (id = 1),
    base_url           VARCHAR(255) NOT NULL,
    key_id             VARCHAR(100) NOT NULL,
    key_secret_enc     TEXT         NOT NULL,
    webhook_secret_enc TEXT,
    merchant_id        UUID,
    merchant_name      VARCHAR(200),
    updated_at         TIMESTAMPTZ  NOT NULL
);

CREATE TABLE recon_runs (
    id          UUID PRIMARY KEY,
    trigger     VARCHAR(20) NOT NULL,
    from_ts     TIMESTAMPTZ NOT NULL,
    to_ts       TIMESTAMPTZ NOT NULL,
    started_at  TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    checked     INT NOT NULL DEFAULT 0,
    matched     INT NOT NULL DEFAULT 0,
    fixed       INT NOT NULL DEFAULT 0,
    open_issues INT NOT NULL DEFAULT 0,
    error       TEXT
);

CREATE TABLE recon_items (
    id             BIGSERIAL PRIMARY KEY,
    run_id         UUID        NOT NULL REFERENCES recon_runs (id),
    kind           VARCHAR(30) NOT NULL,
    bill_no        VARCHAR(64),
    hpg_payment_id UUID,
    billing_value  TEXT,
    hpg_value      TEXT,
    fixed          BOOLEAN     NOT NULL,
    note           TEXT
);
CREATE INDEX ix_recon_items_run ON recon_items (run_id);
