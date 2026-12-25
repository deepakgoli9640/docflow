package com.hpg.merchant.api.dto;

import com.hpg.merchant.application.RegistrationResult;

public record RegistrationResponse(MerchantResponse merchant, ApiKeyCreatedResponse apiKey, String webhookSecret,
        VerificationSentResponse emailVerification, String nextStep) {

    public static RegistrationResponse from(RegistrationResult result) {
        return new RegistrationResponse(MerchantResponse.from(result.merchant()),
                ApiKeyCreatedResponse.from(result.apiKey()), result.webhookSecret(),
                VerificationSentResponse.from(result.emailVerification()),
                "Verify your email: POST /api/v1/merchants/me/email-verification/confirm with the 6-digit code "
                        + "emailed to " + result.merchant().getContactEmail() + ". Then submit KYC with "
                        + "PUT /api/v1/merchants/me/kyc.");
    }

    @Override
    public String toString() {
        return "RegistrationResponse[merchant=" + merchant.id() + ", apiKey=" + apiKey + ", webhookSecret=****]";
    }
}
