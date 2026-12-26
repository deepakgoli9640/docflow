-- Hospital billing as a corporate hospital runs it: patients (UHID), a service/tariff master, OP visits and IP
-- admissions, charges, bills (invoices) with line items, advance deposits and receipts. The original "bills"
-- table stays the record of each amount collected through HPG (a payment link); bill_links ties those to
-- the encounter and invoice they belong to.

CREATE SEQUENCE uhid_seq START 100001;
CREATE TABLE patients (
    id            UUID PRIMARY KEY,
    uhid          VARCHAR(20)  NOT NULL UNIQUE,     -- Unique Health ID: one per patient, for life
    name          VARCHAR(100) NOT NULL,
    gender        VARCHAR(10)  NOT NULL CHECK (gender IN ('MALE', 'FEMALE', 'OTHER')),
    date_of_birth DATE,
    phone         VARCHAR(20)  NOT NULL,
    email         VARCHAR(254),
    address       VARCHAR(255),
    created_at    TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_patients_phone ON patients (phone);
CREATE INDEX ix_patients_name ON patients (lower(name));

-- Service master: everything the hospital charges for.
CREATE TABLE services (
    code               VARCHAR(30)  PRIMARY KEY,
    name               VARCHAR(120) NOT NULL,
    department         VARCHAR(40)  NOT NULL,
    category           VARCHAR(20)  NOT NULL CHECK (category IN ('CONSULTATION', 'LAB', 'RADIOLOGY', 'CARDIOLOGY',
                           'PROCEDURE', 'OT', 'ROOM', 'NURSING', 'PHARMACY', 'CONSUMABLE', 'ADMIN')),
    unit               VARCHAR(20)  NOT NULL DEFAULT 'each',
    variable_price     BOOLEAN      NOT NULL DEFAULT FALSE,   -- pharmacy/consumables: amount entered per issue
    active             BOOLEAN      NOT NULL DEFAULT TRUE
);

-- Tariff: the rate of a service for a rate plan (who pays) and room category. 'ANY' applies to every room.
CREATE TABLE tariffs (
    service_code  VARCHAR(30)   NOT NULL REFERENCES services (code),
    rate_plan     VARCHAR(20)   NOT NULL,
    room_category VARCHAR(20)   NOT NULL,
    rate          NUMERIC(12,2) NOT NULL CHECK (rate >= 0),
    PRIMARY KEY (service_code, rate_plan, room_category)
);

CREATE SEQUENCE encounter_seq START 1;
-- One OP visit or one IP admission.
CREATE TABLE encounters (
    id             UUID PRIMARY KEY,
    encounter_no   VARCHAR(20)  NOT NULL UNIQUE,      -- OP-2026-000001 / IP-2026-000001
    patient_id     UUID         NOT NULL REFERENCES patients (id),
    type           VARCHAR(2)   NOT NULL CHECK (type IN ('OP', 'IP')),
    department     VARCHAR(40)  NOT NULL,
    doctor         VARCHAR(100) NOT NULL,
    room_category  VARCHAR(20),                       -- IP only
    bed            VARCHAR(20),
    rate_plan      VARCHAR(20)  NOT NULL DEFAULT 'CASH',
    status         VARCHAR(20)  NOT NULL,             -- OP: OPEN, BILLED, SETTLED; IP: ADMITTED, DISCHARGED, SETTLED
    opened_at      TIMESTAMPTZ  NOT NULL,
    discharged_at  TIMESTAMPTZ,
    updated_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_encounters_patient ON encounters (patient_id, opened_at DESC);
CREATE INDEX ix_encounters_status ON encounters (type, status);

-- Every chargeable item, posted as it happens (bed-days automatically, the rest by departments).
CREATE TABLE charges (
    id            BIGSERIAL PRIMARY KEY,
    encounter_id  UUID          NOT NULL REFERENCES encounters (id),
    service_code  VARCHAR(30)   NOT NULL REFERENCES services (code),
    description   VARCHAR(160)  NOT NULL,
    quantity      NUMERIC(8,2)  NOT NULL CHECK (quantity > 0),
    unit_rate     NUMERIC(12,2) NOT NULL CHECK (unit_rate >= 0),
    amount        NUMERIC(12,2) NOT NULL,
    service_date  DATE          NOT NULL,
    source        VARCHAR(10)   NOT NULL CHECK (source IN ('MANUAL', 'BED_DAY')),
    posted_by     VARCHAR(60)   NOT NULL,
    posted_at     TIMESTAMPTZ   NOT NULL,
    cancelled_at  TIMESTAMPTZ,
    cancel_reason VARCHAR(255)
);
CREATE INDEX ix_charges_encounter ON charges (encounter_id, service_date, id);
-- A bed-day is posted once per room service per day, however often the posting job runs.
CREATE UNIQUE INDEX ux_charges_bed_day ON charges (encounter_id, service_code, service_date)
    WHERE source = 'BED_DAY' AND cancelled_at IS NULL;

CREATE SEQUENCE invoice_seq START 1;
-- A bill as the patient sees it. OP and FINAL bills are binding; INTERIM bills are running statements.
CREATE TABLE invoices (
    id               UUID PRIMARY KEY,
    invoice_no       VARCHAR(24)   NOT NULL UNIQUE,
    encounter_id     UUID          NOT NULL REFERENCES encounters (id),
    type             VARCHAR(10)   NOT NULL CHECK (type IN ('OP', 'INTERIM', 'FINAL')),
    gross            NUMERIC(12,2) NOT NULL,
    deposits_applied NUMERIC(12,2) NOT NULL DEFAULT 0,
    net_payable      NUMERIC(12,2) NOT NULL,      -- negative: the hospital owes the patient (refund due)
    status           VARCHAR(20)   NOT NULL,      -- STATEMENT (interim), UNPAID, PAID, REFUND_DUE, SETTLED
    created_by       VARCHAR(60)   NOT NULL,
    created_at       TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_invoices_encounter ON invoices (encounter_id, created_at);
-- Only one binding bill per encounter.
CREATE UNIQUE INDEX ux_invoices_binding ON invoices (encounter_id) WHERE type IN ('OP', 'FINAL');

CREATE TABLE invoice_lines (
    invoice_id    UUID          NOT NULL REFERENCES invoices (id),
    line_no       INT           NOT NULL,
    charge_id     BIGINT        REFERENCES charges (id),
    service_code  VARCHAR(30)   NOT NULL,
    category      VARCHAR(20)   NOT NULL,
    description   VARCHAR(160)  NOT NULL,
    service_date  DATE          NOT NULL,
    quantity      NUMERIC(8,2)  NOT NULL,
    unit_rate     NUMERIC(12,2) NOT NULL,
    amount        NUMERIC(12,2) NOT NULL,
    PRIMARY KEY (invoice_id, line_no)
);

-- What an HPG payment link (a row in bills) was for.
CREATE TABLE bill_links (
    bill_id      UUID PRIMARY KEY REFERENCES bills (id),
    purpose      VARCHAR(20) NOT NULL CHECK (purpose IN ('ADVANCE', 'BILL_PAYMENT')),
    encounter_id UUID        NOT NULL REFERENCES encounters (id),
    invoice_id   UUID        REFERENCES invoices (id)
);
CREATE INDEX ix_bill_links_encounter ON bill_links (encounter_id);

CREATE SEQUENCE receipt_seq START 1;
-- Money in or out, whatever the mode. Every rupee the patient paid or got back has a numbered receipt.
CREATE TABLE receipts (
    id            UUID PRIMARY KEY,
    receipt_no    VARCHAR(24)   NOT NULL UNIQUE,
    patient_id    UUID          NOT NULL REFERENCES patients (id),
    encounter_id  UUID          NOT NULL REFERENCES encounters (id),
    invoice_id    UUID          REFERENCES invoices (id),
    kind          VARCHAR(10)   NOT NULL CHECK (kind IN ('ADVANCE', 'PAYMENT', 'REFUND')),
    mode          VARCHAR(10)   NOT NULL CHECK (mode IN ('ONLINE', 'CASH', 'CARD', 'UPI')),
    amount        NUMERIC(12,2) NOT NULL CHECK (amount > 0),
    bill_id       UUID          REFERENCES bills (id),      -- the HPG payment link it came from
    refund_id     UUID          REFERENCES refunds (id),    -- the HPG refund it came from
    reference     VARCHAR(100),                             -- HPG payment/refund id, card approval code, UPI ref
    created_by    VARCHAR(60)   NOT NULL,
    created_at    TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_receipts_encounter ON receipts (encounter_id, created_at);
-- One receipt per collected link and per completed refund, however many webhooks or polls report it.
CREATE UNIQUE INDEX ux_receipts_bill ON receipts (bill_id) WHERE kind <> 'REFUND';
CREATE UNIQUE INDEX ux_receipts_refund ON receipts (refund_id);

-- ---------------------------------------------------------------- service master (sample tertiary-care rates, INR)
INSERT INTO services (code, name, department, category, unit, variable_price) VALUES
 ('REG-FEE',      'Registration fee',                         'Front office',     'ADMIN',        'each', FALSE),
 ('MRD-FEE',      'Medical records (admission file)',         'Front office',     'ADMIN',        'each', FALSE),
 ('CONS-GM',      'Consultation - General Medicine',          'General Medicine', 'CONSULTATION', 'visit', FALSE),
 ('CONS-CARD',    'Consultation - Cardiology',                'Cardiology',       'CONSULTATION', 'visit', FALSE),
 ('CONS-ORTHO',   'Consultation - Orthopaedics',              'Orthopaedics',     'CONSULTATION', 'visit', FALSE),
 ('CONS-PAED',    'Consultation - Paediatrics',               'Paediatrics',      'CONSULTATION', 'visit', FALSE),
 ('VISIT-IP',     'Doctor visit (inpatient)',                 'Clinical',         'CONSULTATION', 'visit', FALSE),
 ('LAB-CBC',      'Complete blood count',                     'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-LFT',      'Liver function test',                      'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-KFT',      'Kidney function test',                     'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-LIPID',    'Lipid profile',                            'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-HBA1C',    'HbA1c',                                    'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-TROP',     'Troponin I',                               'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-URINE',    'Urine routine',                            'Laboratory',       'LAB',          'test', FALSE),
 ('LAB-CULTURE',  'Blood culture and sensitivity',            'Laboratory',       'LAB',          'test', FALSE),
 ('RAD-XR-CHEST', 'X-ray chest PA view',                      'Radiology',        'RADIOLOGY',    'study', FALSE),
 ('RAD-USG-ABD',  'Ultrasound abdomen',                       'Radiology',        'RADIOLOGY',    'study', FALSE),
 ('RAD-CT-BRAIN', 'CT brain (plain)',                         'Radiology',        'RADIOLOGY',    'study', FALSE),
 ('RAD-MRI-KNEE', 'MRI knee',                                 'Radiology',        'RADIOLOGY',    'study', FALSE),
 ('CARD-ECG',     'ECG',                                      'Cardiology',       'CARDIOLOGY',   'test', FALSE),
 ('CARD-ECHO',    '2D echocardiography',                      'Cardiology',       'CARDIOLOGY',   'test', FALSE),
 ('CARD-ANGIO',   'Coronary angiography',                     'Cardiology',       'PROCEDURE',    'procedure', FALSE),
 ('PROC-DRESS',   'Wound dressing',                           'Nursing',          'PROCEDURE',    'each', FALSE),
 ('PROC-PHYSIO',  'Physiotherapy session',                    'Physiotherapy',    'PROCEDURE',    'session', FALSE),
 ('OT-MINOR',     'Operation theatre - minor',                'Surgery',          'OT',           'procedure', FALSE),
 ('OT-MAJOR',     'Operation theatre - major',                'Surgery',          'OT',           'procedure', FALSE),
 ('ANES-GA',      'General anaesthesia',                      'Anaesthesia',      'OT',           'procedure', FALSE),
 ('ROOM-RENT',    'Room rent',                                'Wards',            'ROOM',         'day', FALSE),
 ('NURSING',      'Nursing charges',                          'Wards',            'NURSING',      'day', FALSE),
 ('PHARMACY',     'Pharmacy issue',                           'Pharmacy',         'PHARMACY',     'issue', TRUE),
 ('CONSUMABLES',  'Medical consumables',                      'Stores',           'CONSUMABLE',   'issue', TRUE);

INSERT INTO tariffs (service_code, rate_plan, room_category, rate) VALUES
 ('REG-FEE','CASH','ANY',200), ('MRD-FEE','CASH','ANY',300),
 ('CONS-GM','CASH','ANY',800), ('CONS-CARD','CASH','ANY',1200), ('CONS-ORTHO','CASH','ANY',1000), ('CONS-PAED','CASH','ANY',800),
 ('LAB-CBC','CASH','ANY',350), ('LAB-LFT','CASH','ANY',750), ('LAB-KFT','CASH','ANY',700), ('LAB-LIPID','CASH','ANY',650),
 ('LAB-HBA1C','CASH','ANY',600), ('LAB-TROP','CASH','ANY',1400), ('LAB-URINE','CASH','ANY',200), ('LAB-CULTURE','CASH','ANY',1100),
 ('RAD-XR-CHEST','CASH','ANY',450), ('RAD-USG-ABD','CASH','ANY',1500), ('RAD-CT-BRAIN','CASH','ANY',3500), ('RAD-MRI-KNEE','CASH','ANY',7500),
 ('CARD-ECG','CASH','ANY',300), ('CARD-ECHO','CASH','ANY',2500), ('CARD-ANGIO','CASH','ANY',18000),
 ('PROC-DRESS','CASH','ANY',500), ('PROC-PHYSIO','CASH','ANY',700),
 ('OT-MINOR','CASH','ANY',15000), ('OT-MAJOR','CASH','ANY',45000), ('ANES-GA','CASH','ANY',12000),
 ('PHARMACY','CASH','ANY',0), ('CONSUMABLES','CASH','ANY',0),
 -- Inpatient charges depend on the room the patient chose, as in most corporate hospitals.
 ('VISIT-IP','CASH','GENERAL',600), ('VISIT-IP','CASH','SEMI_PRIVATE',800), ('VISIT-IP','CASH','PRIVATE',1000),
 ('VISIT-IP','CASH','DELUXE',1500), ('VISIT-IP','CASH','ICU',1500),
 ('ROOM-RENT','CASH','GENERAL',2000), ('ROOM-RENT','CASH','SEMI_PRIVATE',3500), ('ROOM-RENT','CASH','PRIVATE',5500),
 ('ROOM-RENT','CASH','DELUXE',9000), ('ROOM-RENT','CASH','ICU',12000),
 ('NURSING','CASH','GENERAL',600), ('NURSING','CASH','SEMI_PRIVATE',800), ('NURSING','CASH','PRIVATE',1000),
 ('NURSING','CASH','DELUXE',1200), ('NURSING','CASH','ICU',3000);
