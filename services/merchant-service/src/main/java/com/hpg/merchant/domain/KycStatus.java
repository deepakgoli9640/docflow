package com.hpg.merchant.domain;

/** Where a merchant's KYC (know-your-customer) check stands. Stored on the merchant row. */
public enum KycStatus {
    /** Nothing submitted yet. */
    NOT_SUBMITTED,
    /** Submitted and waiting for an operations reviewer. */
    SUBMITTED,
    /** A reviewer approved it; the merchant was activated at the same time. */
    APPROVED,
    /** A reviewer rejected it with a note; the merchant can correct and resubmit. */
    REJECTED
}
