package com.hpg.merchant.domain;

/** The steps a newly registered hospital goes through, in order, before it can take payments. */
public enum OnboardingStep {
    REGISTERED,
    EMAIL_VERIFIED,
    KYC_SUBMITTED,
    BANK_ACCOUNT_VERIFIED,
    KYC_APPROVED,
    ACTIVE
}
