package com.hpg.merchant.api;

import com.hpg.merchant.api.dto.KycRequest;
import com.hpg.merchant.api.dto.KycResponse;
import com.hpg.merchant.api.dto.OnboardingResponse;
import com.hpg.merchant.api.dto.VerificationSentResponse;
import com.hpg.merchant.api.dto.VerifyEmailRequest;
import com.hpg.merchant.application.EmailVerificationService;
import com.hpg.merchant.application.KycService;
import com.hpg.web.security.MerchantPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The hospital's side of onboarding: verify the email, submit KYC, follow the checklist. */
@RestController
@RequestMapping("/api/v1/merchants/me")
@Tag(name = "Merchant onboarding", description = "Email verification, KYC and the onboarding checklist")
public class OnboardingController {

    private final EmailVerificationService emailVerification;
    private final KycService kyc;

    public OnboardingController(EmailVerificationService emailVerification, KycService kyc) {
        this.emailVerification = emailVerification;
        this.kyc = kyc;
    }

    @GetMapping("/onboarding")
    @Operation(summary = "My onboarding checklist", description = "Steps done, the next step and who must act.")
    public OnboardingResponse onboarding(MerchantPrincipal principal) {
        return OnboardingResponse.from(kyc.myProgress(principal.merchantId()));
    }

    @PostMapping("/email-verification")
    @Operation(summary = "Email me a new verification code",
            description = "The previous code stops working. At most one code a minute and five an hour.")
    public VerificationSentResponse resendCode(MerchantPrincipal principal) {
        return VerificationSentResponse.from(emailVerification.resend(principal.merchantId()));
    }

    @PostMapping("/email-verification/confirm")
    @Operation(summary = "Verify my email with the 6-digit code",
            description = "Five wrong codes lock the code; request a new one. Codes expire after 10 minutes.")
    public OnboardingResponse confirmCode(MerchantPrincipal principal, @Valid @RequestBody VerifyEmailRequest request) {
        emailVerification.confirm(principal.merchantId(), request.code());
        return OnboardingResponse.from(kyc.myProgress(principal.merchantId()));
    }

    @PutMapping("/kyc")
    @Operation(summary = "Submit (or correct) my KYC",
            description = "Needs a verified email. The bank account is checked at once (₹1 penny drop); "
                    + "operations then review. Allowed until KYC is approved.")
    public KycResponse submitKyc(MerchantPrincipal principal, @Valid @RequestBody KycRequest request) {
        return KycResponse.forMerchant(kyc.submit(principal.merchantId(), request.toDetails()));
    }

    @GetMapping("/kyc")
    @Operation(summary = "My KYC submission and its review")
    public KycResponse myKyc(MerchantPrincipal principal) {
        return KycResponse.forMerchant(kyc.getMine(principal.merchantId()));
    }
}
