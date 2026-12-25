package com.hpg.merchant.domain;

import com.hpg.common.error.ErrorCode;

public enum MerchantErrorCode implements ErrorCode {

    MERCHANT_NOT_FOUND(404, "Merchant not found"),
    MERCHANT_ALREADY_EXISTS(409, "A merchant with this contact email already exists"),
    INVALID_STATE_TRANSITION(409, "Invalid merchant status transition"),
    MERCHANT_DEACTIVATED(409, "Merchant is deactivated"),
    API_KEY_NOT_FOUND(404, "API key not found"),
    API_KEY_LIMIT_REACHED(409, "Maximum number of active API keys reached"),
    LAST_ACTIVE_API_KEY(409, "Cannot revoke the last active API key"),
    LIMIT_EXCEEDS_PLATFORM_MAXIMUM(422, "Configured value exceeds the platform maximum"),
    INVALID_LIMITS(422, "Configured limits are inconsistent"),
    UNSUPPORTED_CURRENCY(422, "Currency is not supported"),
    INVALID_WEBHOOK_URL(422, "Webhook URL is not allowed"),
    EMAIL_ALREADY_VERIFIED(409, "The contact email is already verified"),
    VERIFICATION_CODE_INVALID(422, "The verification code is wrong"),
    VERIFICATION_CODE_EXPIRED(422, "The verification code has expired"),
    VERIFICATION_CODE_LOCKED(409, "Too many wrong codes; request a new code"),
    VERIFICATION_RESEND_TOO_SOON(429, "A code was sent moments ago; wait before asking again"),
    VERIFICATION_SEND_LIMIT(429, "Too many codes requested; try again later"),
    EMAIL_NOT_VERIFIED(409, "Verify the contact email first"),
    KYC_NOT_FOUND(404, "No KYC details have been submitted"),
    KYC_NOT_ALLOWED(409, "KYC can only be submitted while the merchant is pending activation"),
    KYC_ALREADY_APPROVED(409, "KYC is already approved"),
    KYC_NOT_IN_REVIEW(409, "KYC is not waiting for review"),
    INVALID_KYC_DETAILS(422, "The KYC details are inconsistent"),
    BANK_ACCOUNT_NOT_VERIFIED(409, "The bank account check did not pass"),
    ONBOARDING_INCOMPLETE(409, "Onboarding is not complete");

    private final int httpStatus;
    private final String title;

    MerchantErrorCode(int httpStatus, String title) {
        this.httpStatus = httpStatus;
        this.title = title;
    }

    @Override
    public String code() {
        return name();
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String title() {
        return title;
    }
}
