package com.cityhospital.billing.bill;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record Bill(UUID id, String billNo, String patientName, String patientEmail, String patientPhone,
        String description, BigDecimal amount, String currency, BillStatus status, UUID hpgPaymentId,
        String hpgPaymentStatus, String checkoutUrl, Long lastPaymentSequence, BigDecimal refundedAmount,
        Instant paidAt, Instant lastSyncedAt, Instant createdAt, Instant updatedAt) {

    public BigDecimal refundable() {
        return status.isPaid() ? amount.subtract(refundedAmount) : BigDecimal.ZERO;
    }
}
