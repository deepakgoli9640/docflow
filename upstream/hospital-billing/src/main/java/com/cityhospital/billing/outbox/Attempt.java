package com.cityhospital.billing.outbox;

import java.time.Instant;
import java.util.UUID;

public record Attempt(UUID requestId, int attemptNo, String sentKey, Instant startedAt, long durationMs,
        Integer httpStatus, String outcome, boolean replayed, String fault, String detail) {
}
