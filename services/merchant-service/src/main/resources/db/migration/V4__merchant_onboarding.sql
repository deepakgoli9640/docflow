-- Realistic onboarding (docs/14-merchant-onboarding.md): a hospital must verify its email and pass KYC
-- (business identity + bank account check) before operations can activate it.

-- Onboarding progress lives on the merchant row so lists and the merchant's own profile can show it
-- without a join.
ALTER TABLE merchants ADD COLUMN email_verified_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN kyc_status VARCHAR(20) NOT NULL DEFAULT 'NOT_SUBMITTED';
ALTER TABLE merchants ADD CONSTRAINT ck_merchants_kyc_status
    CHECK (kyc_status IN ('NOT_SUBMITTED', 'SUBMITTED', 'APPROVED', 'REJECTED'));

-- Merchants that were already activated before this migration were checked by hand: keep them working.
UPDATE merchants
   SET email_verified_at = created_at,
       kyc_status = 'APPROVED'
 WHERE status <> 'PENDING_ACTIVATION';

-- One active one-time code per merchant. Only a hash of the code is stored.
CREATE TABLE merchant_email_verifications (
    merchant_id     UUID          PRIMARY KEY REFERENCES merchants (id),
    code_hash       VARCHAR(100)  NOT NULL,
    expires_at      TIMESTAMPTZ   NOT NULL,
    failed_attempts INT           NOT NULL DEFAULT 0,
    sends_in_window INT           NOT NULL DEFAULT 1,
    window_started  TIMESTAMPTZ   NOT NULL,
    last_sent_at    TIMESTAMPTZ   NOT NULL,
    version         BIGINT        NOT NULL,
    created_at      TIMESTAMPTZ   NOT NULL,
    updated_at      TIMESTAMPTZ   NOT NULL,
    created_by      VARCHAR(100)  NOT NULL,
    updated_by      VARCHAR(100)  NOT NULL,
    CONSTRAINT ck_merchant_email_verifications_counts CHECK (failed_attempts >= 0 AND sends_in_window >= 0)
);

-- The latest KYC submission of a merchant (each resubmission replaces it; the audit log keeps history).
-- PAN, GSTIN and the bank account number are encrypted (AES-256-GCM); the last four digits of the account
-- are kept in clear so people can recognise the account without decrypting it.
CREATE TABLE merchant_kyc (
    merchant_id              UUID          PRIMARY KEY REFERENCES merchants (id),
    business_type            VARCHAR(30)   NOT NULL,
    pan_enc                  VARCHAR(512)  NOT NULL,
    gstin_enc                VARCHAR(512),
    registration_number      VARCHAR(50)   NOT NULL,
    signatory_name           VARCHAR(100)  NOT NULL,
    signatory_designation    VARCHAR(100)  NOT NULL,
    account_holder_name      VARCHAR(200)  NOT NULL,
    account_number_enc       VARCHAR(512)  NOT NULL,
    account_last4            VARCHAR(4)    NOT NULL,
    ifsc                     VARCHAR(11)   NOT NULL,
    bank_check_status        VARCHAR(20)   NOT NULL,
    bank_registered_name     VARCHAR(200),
    bank_check_reference     VARCHAR(64),
    bank_check_message       VARCHAR(300),
    status                   VARCHAR(20)   NOT NULL,
    submitted_at             TIMESTAMPTZ   NOT NULL,
    reviewed_at              TIMESTAMPTZ,
    reviewed_by              VARCHAR(100),
    review_note              VARCHAR(500),
    version                  BIGINT        NOT NULL,
    created_at               TIMESTAMPTZ   NOT NULL,
    updated_at               TIMESTAMPTZ   NOT NULL,
    created_by               VARCHAR(100)  NOT NULL,
    updated_by               VARCHAR(100)  NOT NULL,
    CONSTRAINT ck_merchant_kyc_business_type CHECK (business_type IN
        ('PRIVATE_LIMITED', 'PUBLIC_LIMITED', 'LLP', 'PARTNERSHIP', 'PROPRIETORSHIP', 'TRUST_OR_SOCIETY', 'GOVERNMENT')),
    CONSTRAINT ck_merchant_kyc_bank_check CHECK (bank_check_status IN ('VERIFIED', 'NAME_MISMATCH', 'FAILED')),
    CONSTRAINT ck_merchant_kyc_status CHECK (status IN ('SUBMITTED', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_merchant_kyc_reviewed CHECK ((status = 'SUBMITTED') = (reviewed_at IS NULL))
);

-- Operations' review queue: oldest submission first.
CREATE INDEX ix_merchants_kyc_queue ON merchants (kyc_status, updated_at) WHERE kyc_status = 'SUBMITTED';
