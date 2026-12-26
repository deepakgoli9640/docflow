-- Cashier shifts: every rupee taken or paid out at a counter belongs to one cashier's shift. At the end of the
-- shift the cashier counts the drawer and declares it without seeing the system figure ("blind close"); a
-- manager or finance verifies the shift and records the deposit. Online money (HPG) belongs to no shift.

CREATE SEQUENCE shift_seq START 1;

CREATE TABLE cashier_shifts (
    id             UUID          PRIMARY KEY,
    shift_no       VARCHAR(24)   NOT NULL UNIQUE,
    cashier        VARCHAR(60)   NOT NULL,
    counter        VARCHAR(40)   NOT NULL,
    opening_float  NUMERIC(12,2) NOT NULL CHECK (opening_float >= 0),
    opened_at      TIMESTAMPTZ   NOT NULL,
    status         VARCHAR(10)   NOT NULL CHECK (status IN ('OPEN', 'CLOSED', 'VERIFIED')),
    closed_at      TIMESTAMPTZ,
    denominations  VARCHAR(300),
    declared_cash  NUMERIC(12,2),
    declared_card  NUMERIC(12,2),
    declared_upi   NUMERIC(12,2),
    expected_cash  NUMERIC(12,2),
    expected_card  NUMERIC(12,2),
    expected_upi   NUMERIC(12,2),
    variance       NUMERIC(12,2) GENERATED ALWAYS AS (
                       (declared_cash + declared_card + declared_upi) - (expected_cash + expected_card + expected_upi)) STORED,
    close_remarks  VARCHAR(255),
    verified_by    VARCHAR(60),
    verified_at    TIMESTAMPTZ,
    deposit_ref    VARCHAR(60),
    verify_remarks VARCHAR(255),
    CHECK (status = 'OPEN' OR declared_cash IS NOT NULL),
    CHECK (verified_by IS NULL OR verified_by <> cashier)          -- the cashier never verifies their own shift
);
-- One open shift per cashier.
CREATE UNIQUE INDEX ux_shifts_open ON cashier_shifts (cashier) WHERE status = 'OPEN';
CREATE INDEX ix_shifts_opened ON cashier_shifts (opened_at);

ALTER TABLE receipts ADD COLUMN shift_id UUID REFERENCES cashier_shifts (id);
CREATE INDEX ix_receipts_shift ON receipts (shift_id);
CREATE INDEX ix_receipts_created ON receipts (created_at);
-- From now on a counter receipt must belong to a shift. NOT VALID: older rows (from before shifts existed) are
-- not checked, every new or changed row is.
ALTER TABLE receipts ADD CONSTRAINT ck_receipts_counter_shift CHECK (mode = 'ONLINE' OR shift_id IS NOT NULL) NOT VALID;
CREATE INDEX ix_invoices_created ON invoices (created_at);
