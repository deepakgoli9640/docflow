package com.hpg.merchant.infrastructure.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;

/**
 * Merchant-related platform settings (application.yml, prefix {@code hpg.merchant}).
 *
 * @param currency            the only currency accepted in this version
 * @param maxActiveApiKeys    2 allows zero-downtime rotation: create new, deploy, revoke old
 * @param allowInsecureWebhooks permits http:// and private hosts for webhooks; local development only
 * @param limits              platform maximums no merchant configuration may exceed
 * @param defaults            configuration given to newly registered merchants
 * @param onboarding          email verification and KYC settings
 */
@Validated
@ConfigurationProperties(prefix = "hpg.merchant")
public record MerchantProperties(
        @NotNull String currency,
        @Min(1) int maxActiveApiKeys,
        boolean allowInsecureWebhooks,
        @Valid @NotNull Limits limits,
        @Valid @NotNull Defaults defaults,
        @Valid @NotNull Onboarding onboarding) {

    public record Limits(
            @NotNull BigDecimal minAmountFloor,
            @NotNull BigDecimal maxAmountPerTransaction,
            @NotNull BigDecimal maxDailyLimit,
            @Min(1) int minPaymentTtlMinutes,
            @Min(1) int maxPaymentTtlMinutes,
            @Min(1) int maxAttempts,
            @Min(1) int maxRefundWindowDays) {
    }

    public record Defaults(
            @NotEmpty Set<String> enabledMethods,
            @NotNull String captureMode,
            @NotNull BigDecimal minAmount,
            @NotNull BigDecimal maxAmountPerTransaction,
            @NotNull BigDecimal dailyLimit,
            @Min(1) int paymentTtlMinutes,
            @Min(1) int maxAttempts,
            @Min(1) int refundWindowDays,
            boolean notifyPatientEmail,
            boolean notifyPatientSms) {
    }

    /**
     * @param codeTtl           how long an emailed verification code works
     * @param maxCodeAttempts   wrong codes allowed before the code stops working
     * @param resendCooldown    minimum gap between two codes
     * @param maxCodesPerWindow codes allowed per {@code codeWindow}
     * @param mailFrom          sender address of onboarding emails
     * @param dashboardUrl      link put in emails so the hospital can continue onboarding
     */
    public record Onboarding(
            @NotNull Duration codeTtl,
            @Min(1) int maxCodeAttempts,
            @NotNull Duration resendCooldown,
            @Min(1) int maxCodesPerWindow,
            @NotNull Duration codeWindow,
            @NotEmpty String mailFrom,
            @NotEmpty String dashboardUrl) {
    }
}
