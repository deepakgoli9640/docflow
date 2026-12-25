package com.cityhospital.billing.his;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** The hospital information system's records (plain values; rules live in HisService). */
public final class Model {

    private Model() {
    }

    public record Patient(UUID id, String uhid, String name, String gender, LocalDate dateOfBirth, String phone,
            String email, String address, Instant createdAt) {

        public Integer age(LocalDate today) {
            return dateOfBirth == null ? null : java.time.Period.between(dateOfBirth, today).getYears();
        }
    }

    public record ServiceItem(String code, String name, String department, String category, String unit,
            boolean variablePrice, boolean active) {
    }

    public record Tariff(String serviceCode, String ratePlan, String roomCategory, BigDecimal rate) {
    }

    public record Encounter(UUID id, String encounterNo, UUID patientId, String type, String department, String doctor,
            String roomCategory, String bed, String ratePlan, String status, Instant openedAt, Instant dischargedAt,
            Instant updatedAt) {

        public boolean isIp() {
            return "IP".equals(type);
        }

        /** Charges can still be posted (not yet billed / discharged). */
        public boolean isOpen() {
            return "OPEN".equals(status) || "ADMITTED".equals(status);
        }
    }

    public record Charge(long id, UUID encounterId, String serviceCode, String category, String description,
            BigDecimal quantity, BigDecimal unitRate, BigDecimal amount, LocalDate serviceDate, String source,
            String postedBy, Instant postedAt, Instant cancelledAt, String cancelReason) {

        public boolean cancelled() {
            return cancelledAt != null;
        }
    }

    public record Invoice(UUID id, String invoiceNo, UUID encounterId, String type, BigDecimal gross,
            BigDecimal depositsApplied, BigDecimal netPayable, String status, String createdBy, Instant createdAt) {
    }

    public record InvoiceLine(int lineNo, String serviceCode, String category, String description, LocalDate serviceDate,
            BigDecimal quantity, BigDecimal unitRate, BigDecimal amount) {
    }

    public record Receipt(UUID id, String receiptNo, UUID patientId, UUID encounterId, UUID invoiceId, String kind,
            String mode, BigDecimal amount, UUID billId, UUID refundId, String reference, String createdBy,
            Instant createdAt) {
    }

    /**
     * An encounter's account. Money held = advances + payments - refunds. Balance = charges - money held:
     * positive, the patient owes; negative, the hospital owes the patient (refund due).
     */
    public record Account(BigDecimal charges, BigDecimal advances, BigDecimal payments, BigDecimal refunds,
            BigDecimal pendingOnline) {

        public BigDecimal held() {
            return advances.add(payments).subtract(refunds);
        }

        public BigDecimal balance() {
            return charges.subtract(held());
        }
    }
}
