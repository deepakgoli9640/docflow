package com.cityhospital.billing.bill;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record Refund(UUID id, UUID billId, BigDecimal amount, String reason, String status, UUID hpgRefundId,
        String hpgStatus, Long lastSequence, String failure, Instant createdAt, Instant updatedAt) {

    public static final String REQUESTED = "REQUESTED";
    public static final String PROCESSING = "PROCESSING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";

    /** Maps HPG's refund status (CREATED, PENDING_APPROVAL, PROCESSING, UNKNOWN, COMPLETED, FAILED). */
    public static String fromHpg(String hpgStatus) {
        return switch (hpgStatus) {
            case "COMPLETED" -> COMPLETED;
            case "FAILED" -> FAILED;
            default -> PROCESSING;
        };
    }

    public boolean isFinal() {
        return COMPLETED.equals(status) || FAILED.equals(status);
    }
}
