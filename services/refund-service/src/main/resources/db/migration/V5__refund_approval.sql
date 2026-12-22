-- HPG-142 refund approval: refunds above the merchant's threshold wait in PENDING_APPROVAL for ops.
-- A new migration rather than edits to V1/V2: Flyway refuses to start when an applied migration changes.
-- IF EXISTS / IF NOT EXISTS: also safe on a database created from the briefly edited V1/V2.

ALTER TABLE merchant_replica ADD COLUMN IF NOT EXISTS refund_approval_threshold NUMERIC(19,2);

ALTER TABLE refunds DROP CONSTRAINT IF EXISTS ck_refunds_status;
ALTER TABLE refunds ADD CONSTRAINT ck_refunds_status
    CHECK (status IN ('CREATED', 'PENDING_APPROVAL', 'PROCESSING', 'UNKNOWN', 'COMPLETED', 'FAILED'));
