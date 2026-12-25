package com.hpg.merchant.application;

import java.time.Duration;

/** Emails sent during onboarding. Delivery is best effort: a failure is logged, never thrown. */
public interface OnboardingMailer {

    void sendVerificationCode(String to, String hospitalName, String code, Duration validFor);

    void sendKycDecision(String to, String hospitalName, boolean approved, String note);
}
