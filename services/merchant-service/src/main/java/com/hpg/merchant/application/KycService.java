package com.hpg.merchant.application;

import com.hpg.common.error.BusinessException;
import com.hpg.merchant.domain.AuditAction;
import com.hpg.merchant.domain.BankCheckResult;
import com.hpg.merchant.domain.BankCheckStatus;
import com.hpg.merchant.domain.KycDetails;
import com.hpg.merchant.domain.Merchant;
import com.hpg.merchant.domain.MerchantErrorCode;
import com.hpg.merchant.domain.MerchantKyc;
import com.hpg.merchant.domain.MerchantStatus;
import com.hpg.merchant.infrastructure.persistence.MerchantKycRepository;
import com.hpg.persistence.Actors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * KYC ("know your customer"): the hospital proves who it is and where its money should go, the bank
 * account is checked automatically, and an operations reviewer approves or rejects. Approval activates the
 * merchant in the same transaction, so "approved but not active" never exists.
 */
@Service
public class KycService {

    private static final Logger log = LoggerFactory.getLogger(KycService.class);

    private final MerchantKycRepository kycs;
    private final MerchantLookup lookup;
    private final BankAccountVerifier bankVerifier;
    private final MerchantOnboardingService onboarding;
    private final OnboardingMailer mailer;
    private final AuditLogger audit;
    private final Clock clock;

    public KycService(MerchantKycRepository kycs, MerchantLookup lookup, BankAccountVerifier bankVerifier,
            MerchantOnboardingService onboarding, OnboardingMailer mailer, AuditLogger audit, Clock clock) {
        this.kycs = kycs;
        this.lookup = lookup;
        this.bankVerifier = bankVerifier;
        this.onboarding = onboarding;
        this.mailer = mailer;
        this.audit = audit;
        this.clock = clock;
    }

    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    public MerchantKyc submit(UUID merchantId, KycDetails details) {
        Merchant merchant = lookup.requireForUpdate(merchantId);
        if (merchant.getStatus() != MerchantStatus.PENDING_ACTIVATION) {
            throw new BusinessException(MerchantErrorCode.KYC_NOT_ALLOWED,
                    "The merchant is " + merchant.getStatus() + "; KYC changes after activation go through support.",
                    Map.of("status", merchant.getStatus().name()));
        }
        if (!merchant.isEmailVerified()) {
            throw new BusinessException(MerchantErrorCode.EMAIL_NOT_VERIFIED,
                    "Verify " + merchant.getContactEmail() + " before submitting KYC.");
        }
        requireGstinMatchesPan(details);

        BankCheckResult bank = bankVerifier.verify(details.accountNumber(), details.ifsc(), details.accountHolderName());
        if (bank.status() == BankCheckStatus.VERIFIED && !NameMatcher.matches(bank.registeredName(), merchant.getLegalName())) {
            bank = new BankCheckResult(BankCheckStatus.NAME_MISMATCH, bank.registeredName(), bank.reference(),
                    "The bank holds this account in the name " + bank.registeredName() + ", not "
                            + merchant.getLegalName() + ".");
        }

        Instant now = clock.instant();
        MerchantKyc kyc = kycs.findById(merchantId).orElse(null);
        boolean resubmission = kyc != null;
        if (kyc == null) {
            kyc = kycs.save(MerchantKyc.submit(merchantId, details, bank, now));
        } else {
            kyc.resubmit(details, bank, now);
        }
        merchant.changeKycStatus(kyc.asMerchantKycStatus());

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("businessType", details.businessType().name());
        auditDetails.put("accountLast4", details.accountLast4());
        auditDetails.put("ifsc", details.ifsc());
        auditDetails.put("bankCheck", bank.status().name());
        auditDetails.put("bankCheckReference", bank.reference());
        auditDetails.put("resubmission", resubmission);
        audit.record(merchantId, AuditAction.KYC_SUBMITTED, auditDetails); // PAN/GSTIN/account never go in the log
        log.info("KYC submitted merchantId={} bankCheck={} resubmission={}", merchantId, bank.status(), resubmission);
        return kyc;
    }

    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional(readOnly = true)
    public MerchantKyc getMine(UUID merchantId) {
        return require(merchantId);
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional(readOnly = true)
    public MerchantKyc getForOps(UUID merchantId) {
        lookup.require(merchantId);
        return require(merchantId);
    }

    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional(readOnly = true)
    public OnboardingProgress myProgress(UUID merchantId) {
        return progressOf(merchantId);
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional(readOnly = true)
    public OnboardingProgress progress(UUID merchantId) {
        return progressOf(merchantId);
    }

    /** Approves KYC and activates the merchant: payments can start once the snapshot reaches the replicas. */
    @PreAuthorize("hasRole('OPS')")
    @Transactional
    public Merchant approve(UUID merchantId, String note) {
        Merchant merchant = lookup.requireForUpdate(merchantId);
        MerchantKyc kyc = require(merchantId);
        if (!merchant.isEmailVerified()) {
            throw new BusinessException(MerchantErrorCode.EMAIL_NOT_VERIFIED, "The contact email is not verified.");
        }
        kyc.approve(Actors.current(), note, clock.instant());
        merchant.changeKycStatus(kyc.asMerchantKycStatus());
        audit.record(merchantId, AuditAction.KYC_APPROVED, Map.of("note", note));
        onboarding.activateAfterKycApproval(merchant, "KYC approved: " + note);
        notifyDecision(merchant, true, note);
        log.info("KYC approved merchantId={}", merchantId);
        return merchant;
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional
    public Merchant reject(UUID merchantId, String note) {
        Merchant merchant = lookup.requireForUpdate(merchantId);
        MerchantKyc kyc = require(merchantId);
        kyc.reject(Actors.current(), note, clock.instant());
        merchant.changeKycStatus(kyc.asMerchantKycStatus());
        audit.record(merchantId, AuditAction.KYC_REJECTED, Map.of("note", note));
        notifyDecision(merchant, false, note);
        log.info("KYC rejected merchantId={}", merchantId);
        return merchant;
    }

    private OnboardingProgress progressOf(UUID merchantId) {
        Merchant merchant = lookup.require(merchantId);
        return OnboardingProgress.of(merchant, kycs.findById(merchantId).orElse(null));
    }

    private MerchantKyc require(UUID merchantId) {
        return kycs.findById(merchantId).orElseThrow(() ->
                new BusinessException(MerchantErrorCode.KYC_NOT_FOUND, "No KYC details have been submitted yet."));
    }

    /** A GSTIN contains the business's PAN in characters 3 to 12; a mismatch means a typo or someone else's GSTIN. */
    private static void requireGstinMatchesPan(KycDetails d) {
        if (d.gstin() != null && !d.gstin().substring(2, 12).equals(d.pan())) {
            throw new BusinessException(MerchantErrorCode.INVALID_KYC_DETAILS,
                    "The GSTIN does not belong to PAN " + d.pan() + " (characters 3-12 of a GSTIN are the PAN).",
                    Map.of("field", "gstin"));
        }
    }

    private void notifyDecision(Merchant merchant, boolean approved, String note) {
        String to = merchant.getContactEmail();
        String name = merchant.getDisplayName();
        AfterCommit.run(() -> mailer.sendKycDecision(to, name, approved, note));
    }
}
