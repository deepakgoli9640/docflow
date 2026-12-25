package com.cityhospital.billing.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.time.ZoneId;

/**
 * @param hpgBaseUrl     default HPG address offered on the Settings page
 * @param publicUrl      how patients' browsers reach this system (HPG sends them back to publicUrl/payments/return)
 * @param webhookUrl     how HPG reaches this system (registered with HPG from the Settings page)
 * @param connectTimeout TCP connect timeout for calls to HPG
 * @param readTimeout    how long to wait for HPG's answer before treating the outcome as unknown
 * @param secretsKey     base64 AES-256 key for stored HPG secrets; when blank a key file in dataDir is used
 * @param dataDir        where the generated key file lives
 * @param zone           the hospital's time zone (nightly reconciliation)
 */
@Validated
@ConfigurationProperties("billing")
public record BillingProperties(
        @NotBlank String hpgBaseUrl,
        @NotBlank String publicUrl,
        @NotBlank String webhookUrl,
        @NotNull Duration connectTimeout,
        @NotNull Duration readTimeout,
        String secretsKey,
        @NotBlank String dataDir,
        @NotNull ZoneId zone,
        @NotNull @Valid Dispatch dispatch,
        @NotNull @Valid Sync sync,
        @NotNull @Valid Webhooks webhooks,
        @NotNull @Valid Desk desk) {

    /**
     * @param interval     how often the outbox is swept (new requests are also sent at once)
     * @param maxAttempts  attempts before a request is parked as FAILED (it can be retried by hand, same key)
     * @param baseBackoff  first retry delay; doubles per attempt, with jitter
     * @param maxBackoff   cap on the retry delay
     * @param lease        how long a claimed request is reserved for one dispatcher
     */
    public record Dispatch(@NotNull Duration interval, @Min(1) int batchSize, @Min(1) int maxAttempts,
            @NotNull Duration baseBackoff, @NotNull Duration maxBackoff, @NotNull Duration lease) {
    }

    /**
     * @param interval   how often the status poller runs
     * @param staleAfter poll a bill when nothing was heard about it for this long (webhooks may be late or lost)
     */
    public record Sync(@NotNull Duration interval, @NotNull Duration staleAfter, @Min(1) int batchSize) {
    }

    /** @param tolerance reject webhooks whose timestamp is further than this from now (replay protection) */
    public record Webhooks(@NotNull Duration tolerance) {
    }

    public record Desk(@NotBlank String username, @NotBlank String password) {
    }
}
