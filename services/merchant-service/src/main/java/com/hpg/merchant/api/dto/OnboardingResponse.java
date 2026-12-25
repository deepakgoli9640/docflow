package com.hpg.merchant.api.dto;

import com.hpg.merchant.application.OnboardingProgress;
import com.hpg.merchant.domain.BankCheckStatus;
import com.hpg.merchant.domain.KycStatus;
import com.hpg.merchant.domain.MerchantStatus;
import com.hpg.merchant.domain.OnboardingStep;

import java.util.List;
import java.util.UUID;

/** The onboarding checklist: which steps are done, what comes next and who must act. */
public record OnboardingResponse(
        UUID merchantId,
        MerchantStatus status,
        boolean emailVerified,
        KycStatus kycStatus,
        BankCheckStatus bankAccountCheck,
        String kycReviewNote,
        List<Step> steps,
        OnboardingStep nextStep,
        String nextAction,
        String waitingOn) {

    public record Step(OnboardingStep step, boolean done) {
    }

    public static OnboardingResponse from(OnboardingProgress p) {
        var m = p.merchant();
        return new OnboardingResponse(m.getId(), m.getStatus(), m.isEmailVerified(), m.getKycStatus(), p.bankCheck(),
                p.kycReviewNote(), p.steps().stream().map(s -> new Step(s.step(), s.done())).toList(), p.nextStep(),
                p.nextAction(), p.waitingOn());
    }
}
