package com.hpg.refund.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Refund states (docs/03-refund-lifecycle.md §5).
 *
 * <pre>
 * CREATED    --provider accepted (pending)-->  PROCESSING
 * CREATED    --provider processed at once-->   COMPLETED
 * CREATED    --provider rejected-->            FAILED      (reservation released)
 * CREATED    --provider call timed out-->      UNKNOWN
 * UNKNOWN    --lookup found it-->              PROCESSING / COMPLETED / FAILED
 * UNKNOWN    --lookup found nothing-->         CREATED     (safe to send again)
 * PROCESSING --webhook / poll-->               COMPLETED / FAILED
 * CREATED    --at or above the merchant's approval threshold--> PENDING_APPROVAL (not sent to the provider)
 * PENDING_APPROVAL --approved by OPS-->        CREATED     (then sent to the provider)
 * </pre>
 */
public enum RefundStatus {
    CREATED,
    PENDING_APPROVAL,
    PROCESSING,
    UNKNOWN,
    COMPLETED,
    FAILED;

    private static final Map<RefundStatus, Set<RefundStatus>> ALLOWED = Map.of(
            CREATED, EnumSet.of(PENDING_APPROVAL, PROCESSING, COMPLETED, FAILED, UNKNOWN),
            PENDING_APPROVAL, EnumSet.of(CREATED, PROCESSING, COMPLETED, FAILED),
            UNKNOWN, EnumSet.of(CREATED, PROCESSING, COMPLETED, FAILED),
            PROCESSING, EnumSet.of(COMPLETED, FAILED),
            COMPLETED, EnumSet.noneOf(RefundStatus.class),
            FAILED, EnumSet.noneOf(RefundStatus.class));

    public boolean canTransitionTo(RefundStatus target) {
        return ALLOWED.get(this).contains(target);
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }
}
