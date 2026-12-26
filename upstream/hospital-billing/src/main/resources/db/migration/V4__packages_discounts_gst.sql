-- Fixed-price packages, discounts with maker-checker approval, and GST on the few taxable hospital items.

-- GST: healthcare services are exempt. Taxable here: room rent above 5,000/day outside ICU (5%, a rule applied
-- in code) and services marked with a rate (e.g. cosmetic procedures, 18%).
ALTER TABLE services ADD COLUMN gst_rate NUMERIC(5,2) NOT NULL DEFAULT 0;
INSERT INTO services (code, name, department, category, unit, variable_price, gst_rate) VALUES
 ('COSM-LASER', 'Cosmetic laser session (aesthetic)', 'Dermatology', 'PROCEDURE', 'session', FALSE, 18),
 ('CONS-DERM',  'Consultation - Dermatology',          'Dermatology', 'CONSULTATION', 'visit', FALSE, 0),
 ('IMPLANT',    'Implant / medical device',            'Stores',      'CONSUMABLE', 'issue', TRUE, 0);
INSERT INTO tariffs (service_code, rate_plan, room_category, rate) VALUES
 ('COSM-LASER','CASH','ANY',6000), ('CONS-DERM','CASH','ANY',900), ('IMPLANT','CASH','ANY',0);

-- A package: one price (by room category) for a planned procedure. It includes the listed categories,
-- a number of days' stay and pharmacy/consumables up to a cap; anything else is billed on top.
CREATE TABLE packages (
    code          VARCHAR(30)   PRIMARY KEY,
    name          VARCHAR(120)  NOT NULL,
    department    VARCHAR(40)   NOT NULL,
    includes      VARCHAR(200)  NOT NULL,          -- comma-separated service categories
    stay_days     INT           NOT NULL CHECK (stay_days > 0),
    pharmacy_cap  NUMERIC(12,2) NOT NULL CHECK (pharmacy_cap >= 0),
    active        BOOLEAN       NOT NULL DEFAULT TRUE
);
CREATE TABLE package_rates (
    package_code  VARCHAR(30)   NOT NULL REFERENCES packages (code),
    room_category VARCHAR(20)   NOT NULL,
    price         NUMERIC(12,2) NOT NULL CHECK (price > 0),
    PRIMARY KEY (package_code, room_category)
);
CREATE TABLE encounter_packages (
    encounter_id  UUID          PRIMARY KEY REFERENCES encounters (id),
    package_code  VARCHAR(30)   NOT NULL REFERENCES packages (code),
    price         NUMERIC(12,2) NOT NULL,
    applied_by    VARCHAR(60)   NOT NULL,
    applied_at    TIMESTAMPTZ   NOT NULL
);

INSERT INTO packages (code, name, department, includes, stay_days, pharmacy_cap) VALUES
 ('PKG-LAP-APPX', 'Laparoscopic appendectomy', 'General Surgery',
  'ROOM,NURSING,OT,CONSULTATION,LAB,PHARMACY,CONSUMABLE', 3, 8000),
 ('PKG-NORMAL-DEL', 'Normal delivery', 'Obstetrics',
  'ROOM,NURSING,PROCEDURE,CONSULTATION,LAB,PHARMACY,CONSUMABLE', 2, 5000),
 ('PKG-CAG', 'Coronary angiography (day care)', 'Cardiology',
  'ROOM,NURSING,PROCEDURE,CONSULTATION,LAB,CARDIOLOGY,PHARMACY,CONSUMABLE', 1, 3000);
INSERT INTO package_rates (package_code, room_category, price) VALUES
 ('PKG-LAP-APPX','GENERAL',65000), ('PKG-LAP-APPX','SEMI_PRIVATE',80000), ('PKG-LAP-APPX','PRIVATE',95000), ('PKG-LAP-APPX','DELUXE',120000),
 ('PKG-NORMAL-DEL','GENERAL',35000), ('PKG-NORMAL-DEL','SEMI_PRIVATE',45000), ('PKG-NORMAL-DEL','PRIVATE',55000), ('PKG-NORMAL-DEL','DELUXE',70000),
 ('PKG-CAG','GENERAL',22000), ('PKG-CAG','SEMI_PRIVATE',25000), ('PKG-CAG','PRIVATE',28000), ('PKG-CAG','DELUXE',32000);

-- Discounts: requested by billing, approved by a manager who is NOT the requester (maker-checker).
CREATE TABLE discounts (
    id            UUID          PRIMARY KEY,
    encounter_id  UUID          NOT NULL REFERENCES encounters (id),
    scope         VARCHAR(20)   NOT NULL,           -- BILL, or one service category (LAB, PHARMACY...)
    kind          VARCHAR(8)    NOT NULL CHECK (kind IN ('PERCENT', 'AMOUNT')),
    value         NUMERIC(12,2) NOT NULL CHECK (value > 0),
    reason_type   VARCHAR(20)   NOT NULL CHECK (reason_type IN ('STAFF', 'SENIOR_CITIZEN', 'HARDSHIP', 'MANAGEMENT', 'SERVICE_RECOVERY')),
    reason        VARCHAR(255)  NOT NULL,
    status        VARCHAR(10)   NOT NULL CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED')),
    requested_by  VARCHAR(60)   NOT NULL,
    requested_at  TIMESTAMPTZ   NOT NULL,
    decided_by    VARCHAR(60),
    decided_at    TIMESTAMPTZ,
    remarks       VARCHAR(255),
    CHECK (kind <> 'PERCENT' OR value <= 100),
    CHECK (decided_by IS NULL OR decided_by <> requested_by)   -- maker-checker, enforced by the database too
);
CREATE INDEX ix_discounts_encounter ON discounts (encounter_id, requested_at);
CREATE INDEX ix_discounts_pending ON discounts (status) WHERE status = 'REQUESTED';
