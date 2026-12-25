package com.cityhospital.billing.bill;

import java.util.EnumSet;
import java.util.Set;

/** The hospital's view of a bill. HPG's payment status is stored next to it, not instead of it. */
public enum BillStatus {
    /** Saved here; the payment request is in the outbox, on its way to HPG. */
    QUEUED,
    /** HPG accepted the request; the patient has a payment link. */
    AWAITING_PAYMENT,
    PAID,
    PAYMENT_FAILED,
    EXPIRED,
    CANCELLED,
    /** HPG refused the request (a 4xx such as an amount above the hospital's limit). */
    REQUEST_REJECTED,
    /** Gave up retrying (HPG down for long). The outcome may be unknown: retry from the outbox, same key. */
    SEND_FAILED,
    PARTIALLY_REFUNDED,
    REFUNDED;

    public static final Set<BillStatus> PAID_STATES = EnumSet.of(PAID, PARTIALLY_REFUNDED, REFUNDED);
    /** A new payment (with a new key) may be requested for the bill. */
    public static final Set<BillStatus> CAN_REQUEST_AGAIN = EnumSet.of(PAYMENT_FAILED, EXPIRED, CANCELLED,
            REQUEST_REJECTED);

    /** Maps HPG's payment status (CREATED, PENDING, PROCESSING, AUTHORIZED, CAPTURED, FAILED, ...). */
    public static BillStatus fromHpgPayment(String hpgStatus) {
        return switch (hpgStatus) {
            case "CAPTURED" -> PAID;
            case "FAILED" -> PAYMENT_FAILED;
            case "EXPIRED" -> EXPIRED;
            case "CANCELLED" -> CANCELLED;
            default -> AWAITING_PAYMENT; // CREATED, PENDING, PROCESSING, AUTHORIZED, UNKNOWN: not final yet
        };
    }

    public boolean isPaid() {
        return PAID_STATES.contains(this);
    }
}
