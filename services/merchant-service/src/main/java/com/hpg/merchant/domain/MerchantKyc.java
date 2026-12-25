package com.hpg.merchant.domain;

import com.hpg.common.error.BusinessException;
import com.hpg.persistence.AuditableEntity;
import com.hpg.persistence.EncryptedStringConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A merchant's latest KYC submission and its review. Identity numbers and the bank account number are
 * encrypted at rest; only the last four digits of the account are stored in clear.
 */
@Entity
@Table(name = "merchant_kyc")
public class MerchantKyc extends AuditableEntity {

    public enum Status { SUBMITTED, APPROVED, REJECTED }

    @Id
    @Column(name = "merchant_id")
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(name = "business_type", nullable = false, length = 30)
    private BusinessType businessType;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "pan_enc", nullable = false, length = 512)
    private String pan;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "gstin_enc", length = 512)
    private String gstin;

    @Column(name = "registration_number", nullable = false, length = 50)
    private String registrationNumber;

    @Column(name = "signatory_name", nullable = false, length = 100)
    private String signatoryName;

    @Column(name = "signatory_designation", nullable = false, length = 100)
    private String signatoryDesignation;

    @Column(name = "account_holder_name", nullable = false, length = 200)
    private String accountHolderName;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "account_number_enc", nullable = false, length = 512)
    private String accountNumber;

    @Column(name = "account_last4", nullable = false, length = 4)
    private String accountLast4;

    @Column(name = "ifsc", nullable = false, length = 11)
    private String ifsc;

    @Enumerated(EnumType.STRING)
    @Column(name = "bank_check_status", nullable = false, length = 20)
    private BankCheckStatus bankCheckStatus;

    @Column(name = "bank_registered_name", length = 200)
    private String bankRegisteredName;

    @Column(name = "bank_check_reference", length = 64)
    private String bankCheckReference;

    @Column(name = "bank_check_message", length = 300)
    private String bankCheckMessage;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private Status status;

    @Column(name = "submitted_at", nullable = false)
    private Instant submittedAt;

    @Column(name = "reviewed_at")
    private Instant reviewedAt;

    @Column(name = "reviewed_by", length = 100)
    private String reviewedBy;

    @Column(name = "review_note", length = 500)
    private String reviewNote;

    protected MerchantKyc() {
        // for JPA
    }

    public static MerchantKyc submit(UUID merchantId, KycDetails details, BankCheckResult bankCheck, Instant now) {
        MerchantKyc kyc = new MerchantKyc();
        kyc.merchantId = Objects.requireNonNull(merchantId, "merchantId");
        kyc.replace(details, bankCheck, now);
        return kyc;
    }

    /** A resubmission replaces every detail and starts a new review. Not allowed after approval. */
    public void resubmit(KycDetails details, BankCheckResult bankCheck, Instant now) {
        if (status == Status.APPROVED) {
            throw new BusinessException(MerchantErrorCode.KYC_ALREADY_APPROVED, "KYC is already approved.");
        }
        replace(details, bankCheck, now);
    }

    public void approve(String reviewer, String note, Instant now) {
        requireInReview();
        if (bankCheckStatus != BankCheckStatus.VERIFIED) {
            throw new BusinessException(MerchantErrorCode.BANK_ACCOUNT_NOT_VERIFIED,
                    "The bank account check result is " + bankCheckStatus + "; ask the hospital to correct it.",
                    Map.of("bankCheckStatus", bankCheckStatus.name()));
        }
        review(Status.APPROVED, reviewer, note, now);
    }

    public void reject(String reviewer, String note, Instant now) {
        requireInReview();
        review(Status.REJECTED, reviewer, note, now);
    }

    private void requireInReview() {
        if (status != Status.SUBMITTED) {
            throw new BusinessException(MerchantErrorCode.KYC_NOT_IN_REVIEW,
                    "KYC is " + status + ", not waiting for review.", Map.of("kycStatus", status.name()));
        }
    }

    private void review(Status outcome, String reviewer, String note, Instant now) {
        this.status = outcome;
        this.reviewedAt = now;
        this.reviewedBy = reviewer;
        this.reviewNote = note;
    }

    private void replace(KycDetails d, BankCheckResult bankCheck, Instant now) {
        this.businessType = d.businessType();
        this.pan = d.pan();
        this.gstin = d.gstin();
        this.registrationNumber = d.registrationNumber();
        this.signatoryName = d.signatoryName();
        this.signatoryDesignation = d.signatoryDesignation();
        this.accountHolderName = d.accountHolderName();
        this.accountNumber = d.accountNumber();
        this.accountLast4 = d.accountLast4();
        this.ifsc = d.ifsc();
        this.bankCheckStatus = bankCheck.status();
        this.bankRegisteredName = bankCheck.registeredName();
        this.bankCheckReference = bankCheck.reference();
        this.bankCheckMessage = bankCheck.message();
        this.status = Status.SUBMITTED;
        this.submittedAt = now;
        this.reviewedAt = null;
        this.reviewedBy = null;
        this.reviewNote = null;
    }

    public KycStatus asMerchantKycStatus() {
        return KycStatus.valueOf(status.name());
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public BusinessType getBusinessType() {
        return businessType;
    }

    public String getPan() {
        return pan;
    }

    public String getGstin() {
        return gstin;
    }

    public String getRegistrationNumber() {
        return registrationNumber;
    }

    public String getSignatoryName() {
        return signatoryName;
    }

    public String getSignatoryDesignation() {
        return signatoryDesignation;
    }

    public String getAccountHolderName() {
        return accountHolderName;
    }

    public String getAccountLast4() {
        return accountLast4;
    }

    public String getIfsc() {
        return ifsc;
    }

    public BankCheckStatus getBankCheckStatus() {
        return bankCheckStatus;
    }

    public String getBankRegisteredName() {
        return bankRegisteredName;
    }

    public String getBankCheckReference() {
        return bankCheckReference;
    }

    public String getBankCheckMessage() {
        return bankCheckMessage;
    }

    public Status getStatus() {
        return status;
    }

    public Instant getSubmittedAt() {
        return submittedAt;
    }

    public Instant getReviewedAt() {
        return reviewedAt;
    }

    public String getReviewedBy() {
        return reviewedBy;
    }

    public String getReviewNote() {
        return reviewNote;
    }
}
