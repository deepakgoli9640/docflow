package com.cityhospital.billing.bill;

import java.util.UUID;

/**
 * Published inside the transaction that changes the money (listeners run in it too), so whatever the rest of
 * the hospital system records about that money commits or rolls back together with it.
 */
public final class MoneyEvents {

    private MoneyEvents() {
    }

    /** A payment link was paid (the HPG payment was captured), whether we heard by answer, webhook, poll or recon. */
    public record LinkPaid(UUID billId, UUID hpgPaymentId) {
    }

    /** An HPG refund completed. */
    public record RefundCompleted(UUID refundId, UUID billId) {
    }

    /** A payment link can no longer be paid (failed, expired, cancelled, refused). */
    public record LinkClosed(UUID billId) {
    }
}
