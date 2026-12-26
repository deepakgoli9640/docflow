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
            boolean variablePrice, boolean active, BigDecimal gstRate) {
    }

    /** A line on a bill: a charge (possibly absorbed by a package), a package, a tax or a discount. */
    public record BillLine(Long chargeId, String serviceCode, String category, String description, LocalDate serviceDate,
            BigDecimal quantity, BigDecimal unitRate, BigDecimal amount, String remark) {
    }

    public record PackageDef(String code, String name, String department, java.util.Set<String> includes,
            int stayDays, BigDecimal pharmacyCap, boolean active) {
    }

    public record EncounterPackage(UUID encounterId, String packageCode, BigDecimal price, String appliedBy,
            Instant appliedAt) {
    }

    public record Discount(UUID id, UUID encounterId, String scope, String kind, BigDecimal value, String reasonType,
            String reason, String status, String requestedBy, Instant requestedAt, String decidedBy, Instant decidedAt,
            String remarks) {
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

    /**
     * A bill. With a payer: gross = payerAmount + patientAmount, and the deductions explain why the payer pays less
     * than the gross. netPayable = patientAmount - deposits applied (negative: refund due).
     */
    public record Invoice(UUID id, String invoiceNo, UUID encounterId, String type, BigDecimal gross,
            BigDecimal depositsApplied, BigDecimal netPayable, String status, String createdBy, Instant createdAt,
            String payerCode, BigDecimal nonPayable, BigDecimal proportionateCut, BigDecimal copayAmount,
            BigDecimal overLimit, BigDecimal payerAmount, BigDecimal patientAmount) {

        public boolean hasPayer() {
            return payerCode != null;
        }
    }

    public record InvoiceLine(int lineNo, String serviceCode, String category, String description, LocalDate serviceDate,
            BigDecimal quantity, BigDecimal unitRate, BigDecimal amount, BigDecimal admissible, String remark) {
    }

    public record Payer(String code, String name, String type, String tpa, String ratePlan, int creditDays,
            boolean active) {

        public boolean isInsurer() {
            return "INSURER".equals(type);
        }
    }

    public record Coverage(UUID encounterId, String payerCode, String policyNo, String memberId, BigDecimal sumInsured,
            BigDecimal copayPct, BigDecimal roomRentLimit, String createdBy, Instant createdAt) {
    }

    public record Preauth(UUID id, String preauthNo, UUID encounterId, String kind, BigDecimal requestedAmount,
            String diagnosis, String status, BigDecimal approvedAmount, String tpaReference, String remarks,
            String requestedBy, Instant requestedAt, String decidedBy, Instant decidedAt) {

        public boolean isOpen() {
            return "REQUESTED".equals(status) || "QUERY".equals(status);
        }
    }

    public record Claim(UUID id, String claimNo, UUID encounterId, UUID invoiceId, String payerCode,
            BigDecimal claimAmount, String status, BigDecimal settledAmount, BigDecimal tdsAmount,
            BigDecimal disallowedAmount, String disallowanceAction, String utr, String remarks, Instant submittedAt,
            Instant dueAt, String settledBy, Instant settledAt) {

        /** What the patient must pay because the payer disallowed it (if the hospital chose to bill the patient). */
        public BigDecimal recoveredFromPatient() {
            return "BILL_PATIENT".equals(disallowanceAction) && disallowedAmount != null ? disallowedAmount
                    : BigDecimal.ZERO;
        }
    }

    public record Receipt(UUID id, String receiptNo, UUID patientId, UUID encounterId, UUID invoiceId, String kind,
            String mode, BigDecimal amount, UUID billId, UUID refundId, String reference, String createdBy,
            Instant createdAt, UUID shiftId) {
    }

    /** A cashier's shift at a counter. Expected figures are filled in at close, from the shift's receipts. */
    public record Shift(UUID id, String shiftNo, String cashier, String counter, BigDecimal openingFloat,
            Instant openedAt, String status, Instant closedAt, String denominations, BigDecimal declaredCash,
            BigDecimal declaredCard, BigDecimal declaredUpi, BigDecimal expectedCash, BigDecimal expectedCard,
            BigDecimal expectedUpi, BigDecimal variance, String closeRemarks, String verifiedBy, Instant verifiedAt,
            String depositRef, String verifyRemarks) {

        public boolean isOpen() {
            return "OPEN".equals(status);
        }

        public BigDecimal cashVariance() {
            return declaredCash == null ? null : declaredCash.subtract(expectedCash);
        }

        public BigDecimal cardVariance() {
            return declaredCard == null ? null : declaredCard.subtract(expectedCard);
        }

        public BigDecimal upiVariance() {
            return declaredUpi == null ? null : declaredUpi.subtract(expectedUpi);
        }
    }

    /**
     * An encounter's account. Money held = advances + payments - refunds. The payer's share (insurer, employer) is
     * not the patient's to pay. Balance = charges - payer share - money held: positive, the patient owes; negative,
     * the hospital owes the patient (refund due). Before the final bill the payer share is an estimate (what is
     * approved so far, at most the charges).
     */
    public record Account(BigDecimal charges, BigDecimal advances, BigDecimal payments, BigDecimal refunds,
            BigDecimal pendingOnline, BigDecimal payerShare, boolean payerShareEstimated) {

        public BigDecimal held() {
            return advances.add(payments).subtract(refunds);
        }

        public BigDecimal patientShare() {
            return charges.subtract(payerShare);
        }

        public BigDecimal balance() {
            return patientShare().subtract(held());
        }
    }
}
