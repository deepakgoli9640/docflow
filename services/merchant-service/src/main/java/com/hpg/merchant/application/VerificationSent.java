package com.hpg.merchant.application;

import java.time.Instant;

/** A verification code went out (or will, once the transaction commits). */
public record VerificationSent(String sentTo, Instant expiresAt, long resendAfterSeconds) {
}
