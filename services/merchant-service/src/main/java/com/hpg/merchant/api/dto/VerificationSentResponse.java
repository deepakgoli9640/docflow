package com.hpg.merchant.api.dto;

import com.hpg.merchant.application.VerificationSent;

import java.time.Instant;

public record VerificationSentResponse(String sentTo, Instant expiresAt, long resendAfterSeconds) {

    public static VerificationSentResponse from(VerificationSent sent) {
        return new VerificationSentResponse(sent.sentTo(), sent.expiresAt(), sent.resendAfterSeconds());
    }
}
