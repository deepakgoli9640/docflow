package com.cityhospital.billing.bill;

import java.time.Instant;

public record HistoryEntry(Instant at, String fromStatus, String toStatus, String source, String note) {
}
