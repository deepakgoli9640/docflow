-- Insurance (cashless, through a TPA) and corporate credit. A payer pays part of the bill; the patient pays the rest.

-- Who else pays: insurers (claims handled by a TPA) and employers with a credit agreement.
CREATE TABLE payers (
    code        VARCHAR(20)  PRIMARY KEY,
    name        VARCHAR(120) NOT NULL,
    type        VARCHAR(10)  NOT NULL CHECK (type IN ('INSURER', 'CORPORATE')),
    tpa         VARCHAR(120),                       -- third-party administrator that processes the insurer's claims
    rate_plan   VARCHAR(20)  NOT NULL,              -- the tariff the hospital agreed with this payer
    credit_days INT          NOT NULL,              -- the claim should be paid within this many days
    active      BOOLEAN      NOT NULL DEFAULT TRUE
);

-- The policy (or employer letter) covering one visit or admission.
CREATE TABLE coverages (
    encounter_id     UUID          PRIMARY KEY REFERENCES encounters (id),
    payer_code       VARCHAR(20)   NOT NULL REFERENCES payers (code),
    policy_no        VARCHAR(40)   NOT NULL,
    member_id        VARCHAR(40)   NOT NULL,
    sum_insured      NUMERIC(12,2) NOT NULL CHECK (sum_insured > 0),  -- for a corporate payer: the credit limit
    copay_pct        NUMERIC(5,2)  NOT NULL DEFAULT 0 CHECK (copay_pct >= 0 AND copay_pct <= 100),
    room_rent_limit  NUMERIC(12,2) CHECK (room_rent_limit > 0),       -- per day; NULL means no cap
    created_by       VARCHAR(60)   NOT NULL,
    created_at       TIMESTAMPTZ   NOT NULL
);

CREATE SEQUENCE preauth_seq START 1;
-- Cashless pre-authorisation: the hospital asks the TPA to guarantee an amount; enhancements ask for more.
CREATE TABLE preauths (
    id               UUID          PRIMARY KEY,
    preauth_no       VARCHAR(24)   NOT NULL UNIQUE,
    encounter_id     UUID          NOT NULL REFERENCES encounters (id),
    kind             VARCHAR(12)   NOT NULL CHECK (kind IN ('INITIAL', 'ENHANCEMENT')),
    requested_amount NUMERIC(12,2) NOT NULL CHECK (requested_amount > 0),
    diagnosis        VARCHAR(200)  NOT NULL,
    status           VARCHAR(10)   NOT NULL CHECK (status IN ('REQUESTED', 'QUERY', 'APPROVED', 'DENIED')),
    approved_amount  NUMERIC(12,2),
    tpa_reference    VARCHAR(60),
    remarks          VARCHAR(255),
    requested_by     VARCHAR(60)   NOT NULL,
    requested_at     TIMESTAMPTZ   NOT NULL,
    decided_by       VARCHAR(60),
    decided_at       TIMESTAMPTZ
);
CREATE INDEX ix_preauths_encounter ON preauths (encounter_id, requested_at);
-- Only one request waits for the TPA at a time.
CREATE UNIQUE INDEX ux_preauths_open ON preauths (encounter_id) WHERE status IN ('REQUESTED', 'QUERY');

-- The split, kept on the binding bill: what the payer pays and why the rest falls on the patient.
ALTER TABLE invoices
    ADD COLUMN payer_code          VARCHAR(20) REFERENCES payers (code),
    ADD COLUMN non_payable         NUMERIC(12,2) NOT NULL DEFAULT 0,  -- items the policy never pays
    ADD COLUMN proportionate_cut   NUMERIC(12,2) NOT NULL DEFAULT 0,  -- room above the limit, and the linked charges
    ADD COLUMN copay_amount        NUMERIC(12,2) NOT NULL DEFAULT 0,
    ADD COLUMN over_limit          NUMERIC(12,2) NOT NULL DEFAULT 0,  -- above the approved amount / credit limit
    ADD COLUMN payer_amount        NUMERIC(12,2) NOT NULL DEFAULT 0,
    ADD COLUMN patient_amount      NUMERIC(12,2);
UPDATE invoices SET patient_amount = gross;
ALTER TABLE invoices ALTER COLUMN patient_amount SET NOT NULL;

ALTER TABLE invoice_lines
    ADD COLUMN admissible NUMERIC(12,2),           -- what the payer would accept for this line, before co-pay and cap
    ADD COLUMN remark     VARCHAR(120);

CREATE SEQUENCE claim_seq START 1;
-- The bill sent to the payer, and what it actually paid.
CREATE TABLE claims (
    id                 UUID          PRIMARY KEY,
    claim_no           VARCHAR(24)   NOT NULL UNIQUE,
    encounter_id       UUID          NOT NULL UNIQUE REFERENCES encounters (id),
    invoice_id         UUID          NOT NULL REFERENCES invoices (id),
    payer_code         VARCHAR(20)   NOT NULL REFERENCES payers (code),
    claim_amount       NUMERIC(12,2) NOT NULL CHECK (claim_amount > 0),
    status             VARCHAR(16)   NOT NULL CHECK (status IN ('SUBMITTED', 'SETTLED', 'PARTLY_SETTLED', 'REJECTED')),
    settled_amount     NUMERIC(12,2),             -- money received in the bank
    tds_amount         NUMERIC(12,2),             -- income tax the payer deducted at source (claimed back by the hospital)
    disallowed_amount  NUMERIC(12,2),             -- what the payer refused to pay
    disallowance_action VARCHAR(12) CHECK (disallowance_action IN ('WRITE_OFF', 'BILL_PATIENT')),
    utr                VARCHAR(40),               -- bank transfer reference
    remarks            VARCHAR(255),
    submitted_at       TIMESTAMPTZ   NOT NULL,
    due_at             TIMESTAMPTZ   NOT NULL,
    settled_by         VARCHAR(60),
    settled_at         TIMESTAMPTZ
);
CREATE INDEX ix_claims_status ON claims (status, due_at);

-- ---------------------------------------------------------------- sample payers and negotiated tariffs
INSERT INTO payers (code, name, type, tpa, rate_plan, credit_days) VALUES
 ('SUNSHIELD', 'Sunshield General Insurance (demo)', 'INSURER', 'Medilink TPA (demo)', 'INSURANCE', 30),
 ('NAVRAKSHA', 'Navraksha Health Insurance (demo)', 'INSURER', 'CareAssist TPA (demo)', 'INSURANCE', 45),
 ('ORBITSOFT', 'Orbitsoft Technologies (demo employer)', 'CORPORATE', NULL, 'CORPORATE', 60);

-- Insurers get network (PPN) rates on inpatient packages of services; corporates get 10% off consultations and tests.
INSERT INTO tariffs (service_code, rate_plan, room_category, rate)
SELECT service_code, 'CORPORATE', room_category, round(rate * 0.90, 0)
  FROM tariffs WHERE rate_plan = 'CASH' AND service_code IN (SELECT code FROM services
       WHERE category IN ('CONSULTATION', 'LAB', 'RADIOLOGY', 'CARDIOLOGY'));
INSERT INTO tariffs (service_code, rate_plan, room_category, rate) VALUES
 ('ROOM-RENT','INSURANCE','GENERAL',1800), ('ROOM-RENT','INSURANCE','SEMI_PRIVATE',3200), ('ROOM-RENT','INSURANCE','PRIVATE',5000),
 ('ROOM-RENT','INSURANCE','DELUXE',8000), ('ROOM-RENT','INSURANCE','ICU',11000),
 ('OT-MINOR','INSURANCE','ANY',13500), ('OT-MAJOR','INSURANCE','ANY',40000), ('ANES-GA','INSURANCE','ANY',11000),
 ('CARD-ANGIO','INSURANCE','ANY',16000);
