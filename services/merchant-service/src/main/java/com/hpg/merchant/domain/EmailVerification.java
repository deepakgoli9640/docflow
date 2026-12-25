package com.hpg.merchant.domain;

import com.hpg.common.error.BusinessException;
import com.hpg.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The one-time code that proves a merchant controls its contact email. One row per merchant; sending a
 * new code replaces the old one. Only a hash of the code is stored, like a password.
 */
@Entity
@Table(name = "merchant_email_verifications")
public class EmailVerification extends AuditableEntity {

    @Id
    @Column(name = "merchant_id")
    private UUID merchantId;

    @Column(name = "code_hash", nullable = false, length = 100)
    private String codeHash;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    /** Codes sent since {@link #windowStarted}; limits how many emails one merchant can trigger. */
    @Column(name = "sends_in_window", nullable = false)
    private int sendsInWindow;

    @Column(name = "window_started", nullable = false)
    private Instant windowStarted;

    @Column(name = "last_sent_at", nullable = false)
    private Instant lastSentAt;

    protected EmailVerification() {
        // for JPA
    }

    public static EmailVerification first(UUID merchantId, String codeHash, Instant now, Duration ttl) {
        EmailVerification v = new EmailVerification();
        v.merchantId = Objects.requireNonNull(merchantId, "merchantId");
        v.codeHash = codeHash;
        v.expiresAt = now.plus(ttl);
        v.sendsInWindow = 1;
        v.windowStarted = now;
        v.lastSentAt = now;
        return v;
    }

    /**
     * Refuses a new code if one went out less than {@code cooldown} ago, or if {@code maxPerWindow} codes
     * were already sent within {@code window}. Both protect the merchant's inbox and our email reputation.
     */
    public void requireCanResend(Instant now, Duration cooldown, int maxPerWindow, Duration window) {
        Duration sinceLast = Duration.between(lastSentAt, now);
        if (sinceLast.compareTo(cooldown) < 0) {
            long wait = cooldown.minus(sinceLast).toSeconds() + 1;
            throw new BusinessException(MerchantErrorCode.VERIFICATION_RESEND_TOO_SOON,
                    "Wait " + wait + " seconds before asking for another code.", Map.of("retryAfterSeconds", wait));
        }
        boolean windowOver = !now.isBefore(windowStarted.plus(window));
        if (!windowOver && sendsInWindow >= maxPerWindow) {
            long wait = Duration.between(now, windowStarted.plus(window)).toSeconds() + 1;
            throw new BusinessException(MerchantErrorCode.VERIFICATION_SEND_LIMIT,
                    maxPerWindow + " codes were sent recently. Try again in " + (wait / 60 + 1) + " minutes.",
                    Map.of("retryAfterSeconds", wait));
        }
    }

    /** Replaces the code with a fresh one; the old code stops working and wrong attempts start from zero. */
    public void reissue(String newCodeHash, Instant now, Duration ttl, Duration window) {
        if (!now.isBefore(windowStarted.plus(window))) {
            windowStarted = now;
            sendsInWindow = 0;
        }
        sendsInWindow++;
        codeHash = newCodeHash;
        expiresAt = now.plus(ttl);
        failedAttempts = 0;
        lastSentAt = now;
    }

    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    public boolean isLocked(int maxAttempts) {
        return failedAttempts >= maxAttempts;
    }

    /** Counts a wrong code and returns how many tries are left. */
    public int recordFailedAttempt(int maxAttempts) {
        failedAttempts++;
        return Math.max(0, maxAttempts - failedAttempts);
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getCodeHash() {
        return codeHash;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public int getFailedAttempts() {
        return failedAttempts;
    }
}
