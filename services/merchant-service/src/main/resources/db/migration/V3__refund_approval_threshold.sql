-- Refunds of at least this amount need approval. NULL = no refund needs approval (existing merchants).
-- Same currency as the other limits (merchant_configurations.currency).
ALTER TABLE merchant_configurations ADD COLUMN refund_approval_threshold NUMERIC(19, 2);

ALTER TABLE merchant_configurations ADD CONSTRAINT ck_merchant_configurations_refund_approval_threshold
    CHECK (refund_approval_threshold IS NULL
           OR (refund_approval_threshold > 0 AND refund_approval_threshold <= max_amount_per_txn));
