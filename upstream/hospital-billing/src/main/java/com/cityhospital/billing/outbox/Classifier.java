package com.cityhospital.billing.outbox;

import java.util.Set;

/**
 * What to do with an HTTP answer from HPG. The rule of thumb: retry what may succeed later (with the same
 * key), stop on what never will, and treat "already exists" as success when we can find the original.
 */
public final class Classifier {

    public enum Decision {
        /** 2xx: done (possibly a replay of an earlier attempt). */
        SUCCESS,
        /** Temporary: try again later with the same Idempotency-Key. */
        RETRY,
        /** 409 DUPLICATE_PAYMENT: HPG already has a live payment for this bill; link it. */
        LINK_EXISTING,
        /** A 4xx that will not change on retry (validation, limits, refund rules). */
        REJECTED
    }

    private static final Set<String> RETRYABLE_CODES = Set.of(
            "REQUEST_IN_PROGRESS",          // the same key is still being processed
            "PAYMENT_NOT_YET_REFUNDABLE",   // capture just happened; refund-service has not seen it yet
            "MERCHANT_NOT_ACTIVE",          // activation is still on its way to payment-service
            "RATE_LIMITED");

    private Classifier() {
    }

    public static Decision classify(int status, String errorCode) {
        if (status >= 200 && status < 300) {
            return Decision.SUCCESS;
        }
        if (status == 409 && "DUPLICATE_PAYMENT".equals(errorCode)) {
            return Decision.LINK_EXISTING;
        }
        if (errorCode != null && RETRYABLE_CODES.contains(errorCode)) {
            return Decision.RETRY;
        }
        if (status == 401 || status == 408 || status == 425 || status == 429 || status >= 500) {
            return Decision.RETRY;
        }
        return Decision.REJECTED;
    }
}
