package com.hpg.merchant.application;

import com.hpg.merchant.domain.BankCheckStatus;
import com.hpg.merchant.domain.KycStatus;
import com.hpg.merchant.domain.Merchant;
import com.hpg.merchant.domain.MerchantKyc;
import com.hpg.merchant.domain.MerchantStatus;
import com.hpg.merchant.domain.OnboardingStep;

import java.util.ArrayList;
import java.util.List;

/**
 * A checklist of the onboarding steps and what to do next, worked out from the merchant and its KYC.
 * The hospital and operations see the same checklist.
 *
 * @param nextStep   the first step not yet done (null once active)
 * @param nextAction plain-language instruction for whoever must act next
 * @param waitingOn  who must act next: MERCHANT, OPERATIONS or NOBODY
 */
public record OnboardingProgress(Merchant merchant, BankCheckStatus bankCheck, String kycReviewNote,
        List<Step> steps, OnboardingStep nextStep, String nextAction, String waitingOn) {

    public record Step(OnboardingStep step, boolean done) {
    }

    public static OnboardingProgress of(Merchant m, MerchantKyc kyc) {
        boolean active = m.getStatus() != MerchantStatus.PENDING_ACTIVATION;
        boolean email = m.isEmailVerified();
        KycStatus kycStatus = m.getKycStatus();
        boolean submitted = kycStatus == KycStatus.SUBMITTED || kycStatus == KycStatus.APPROVED;
        BankCheckStatus bank = kyc == null ? null : kyc.getBankCheckStatus();
        boolean bankOk = bank == BankCheckStatus.VERIFIED || (kyc == null && kycStatus == KycStatus.APPROVED);
        boolean approved = kycStatus == KycStatus.APPROVED;

        List<Step> steps = new ArrayList<>();
        steps.add(new Step(OnboardingStep.REGISTERED, true));
        steps.add(new Step(OnboardingStep.EMAIL_VERIFIED, email));
        steps.add(new Step(OnboardingStep.KYC_SUBMITTED, submitted));
        steps.add(new Step(OnboardingStep.BANK_ACCOUNT_VERIFIED, submitted && bankOk));
        steps.add(new Step(OnboardingStep.KYC_APPROVED, approved));
        steps.add(new Step(OnboardingStep.ACTIVE, m.getStatus() == MerchantStatus.ACTIVE));

        String note = kyc == null ? null : kyc.getReviewNote();
        if (active) {
            return switch (m.getStatus()) {
                case ACTIVE -> new OnboardingProgress(m, bank, note, steps, null,
                        "Onboarding complete. The hospital can take payments.", "NOBODY");
                case SUSPENDED -> new OnboardingProgress(m, bank, note, steps, OnboardingStep.ACTIVE,
                        "Suspended by HPG operations: " + m.getStatusReason(), "OPERATIONS");
                default -> new OnboardingProgress(m, bank, note, steps, null,
                        "The account is closed.", "NOBODY");
            };
        }
        if (!email) {
            return new OnboardingProgress(m, bank, note, steps, OnboardingStep.EMAIL_VERIFIED,
                    "Enter the 6-digit code emailed to " + m.getContactEmail() + ".", "MERCHANT");
        }
        if (kycStatus == KycStatus.NOT_SUBMITTED) {
            return new OnboardingProgress(m, bank, note, steps, OnboardingStep.KYC_SUBMITTED,
                    "Submit the business, signatory and bank account details (KYC).", "MERCHANT");
        }
        if (kycStatus == KycStatus.REJECTED) {
            return new OnboardingProgress(m, bank, note, steps, OnboardingStep.KYC_SUBMITTED,
                    "KYC was not approved: " + note + " Correct the details and submit again.", "MERCHANT");
        }
        if (!bankOk) {
            return new OnboardingProgress(m, bank, note, steps, OnboardingStep.BANK_ACCOUNT_VERIFIED,
                    bank == BankCheckStatus.FAILED
                            ? "The bank account check failed. Check the account number and IFSC, then submit again."
                            : "The bank account is not in the hospital's legal name (" + m.getLegalName()
                                    + "). Use the hospital's own account and submit again.",
                    "MERCHANT");
        }
        return new OnboardingProgress(m, bank, note, steps, OnboardingStep.KYC_APPROVED,
                "KYC is waiting for review by HPG operations.", "OPERATIONS");
    }
}
