package com.hpg.merchant.domain;

import com.hpg.persistence.AuditableEntity;
import com.hpg.common.error.BusinessException;
import com.hpg.common.id.Ids;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A hospital registered with the gateway. Aggregate root of merchant-service. */
@Entity
@Table(name = "merchants")
public class Merchant extends AuditableEntity {

    @Id
    private UUID id;

    @Column(name = "legal_name", nullable = false, length = 200)
    private String legalName;

    @Column(name = "display_name", nullable = false, length = 100)
    private String displayName;

    @Column(name = "contact_email", nullable = false, length = 254)
    private String contactEmail;

    @Column(name = "contact_phone", length = 20)
    private String contactPhone;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private MerchantStatus status;

    @Column(name = "status_reason", length = 500)
    private String statusReason;

    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "kyc_status", nullable = false, length = 20)
    private KycStatus kycStatus;

    protected Merchant() {
        // for JPA
    }

    private Merchant(UUID id, String legalName, String displayName, String contactEmail, String contactPhone) {
        this.id = id;
        this.legalName = legalName;
        this.displayName = displayName;
        this.contactEmail = contactEmail;
        this.contactPhone = contactPhone;
        this.status = MerchantStatus.PENDING_ACTIVATION;
        this.kycStatus = KycStatus.NOT_SUBMITTED;
    }

    public static Merchant register(String legalName, String displayName, String contactEmail, String contactPhone) {
        Objects.requireNonNull(legalName, "legalName");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(contactEmail, "contactEmail");
        return new Merchant(Ids.newId(), legalName.trim(), displayName.trim(), normaliseEmail(contactEmail),
                contactPhone == null ? null : contactPhone.trim());
    }

    /** Emails are compared case-insensitively; store one canonical form so the unique constraint works. */
    public static String normaliseEmail(String email) {
        return email.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public void changeStatus(MerchantStatus target, String reason) {
        if (!status.canTransitionTo(target)) {
            throw new BusinessException(MerchantErrorCode.INVALID_STATE_TRANSITION,
                    "Merchant cannot move from " + status + " to " + target + ".",
                    Map.of("currentStatus", status.name(), "allowedTransitions", status.allowedNext()));
        }
        this.status = target;
        this.statusReason = reason;
    }

    public void markEmailVerified(Instant at) {
        this.emailVerifiedAt = Objects.requireNonNull(at, "at");
    }

    public boolean isEmailVerified() {
        return emailVerifiedAt != null;
    }

    /** Only KYC code moves this; the rules about when it may move live in the KYC service. */
    public void changeKycStatus(KycStatus kycStatus) {
        this.kycStatus = Objects.requireNonNull(kycStatus, "kycStatus");
    }

    /**
     * What still stands between a pending merchant and activation, in the order the merchant must do it.
     * Empty once the email is verified and KYC is approved.
     */
    public List<OnboardingStep> missingForActivation() {
        List<OnboardingStep> missing = new ArrayList<>();
        if (!isEmailVerified()) {
            missing.add(OnboardingStep.EMAIL_VERIFIED);
        }
        if (kycStatus != KycStatus.APPROVED) {
            missing.add(OnboardingStep.KYC_APPROVED);
        }
        return missing;
    }

    public void updateProfile(String displayName, String contactPhone) {
        requireNotDeactivated();
        if (displayName != null) {
            this.displayName = displayName.trim();
        }
        if (contactPhone != null) {
            this.contactPhone = contactPhone.trim();
        }
    }

    public void requireNotDeactivated() {
        if (status == MerchantStatus.DEACTIVATED) {
            throw new BusinessException(MerchantErrorCode.MERCHANT_DEACTIVATED, "Merchant " + id + " is deactivated.");
        }
    }

    public UUID getId() {
        return id;
    }

    public String getLegalName() {
        return legalName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getContactEmail() {
        return contactEmail;
    }

    public String getContactPhone() {
        return contactPhone;
    }

    public MerchantStatus getStatus() {
        return status;
    }

    public String getStatusReason() {
        return statusReason;
    }

    public Instant getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    public KycStatus getKycStatus() {
        return kycStatus;
    }
}
