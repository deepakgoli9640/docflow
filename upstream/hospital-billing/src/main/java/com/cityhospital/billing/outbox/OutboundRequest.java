package com.cityhospital.billing.outbox;

import java.time.Instant;
import java.util.UUID;

/** A call we owe HPG. Its idempotencyKey is fixed when the row is written and never changes. */
public record OutboundRequest(UUID id, UUID billId, UUID refundId, Operation operation, String idempotencyKey,
        String requestBody, String status, int attempts, Instant nextAttemptAt, Integer lastHttpStatus,
        String lastErrorCode, String lastError, Instant createdAt, Instant updatedAt, Instant completedAt) {

    public static final String PENDING = "PENDING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
}
