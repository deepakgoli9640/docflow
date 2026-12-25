package com.hpg.merchant.domain;

import com.hpg.common.error.BusinessException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmailVerificationTest {

    static final Duration TTL = Duration.ofMinutes(10);
    static final Duration COOLDOWN = Duration.ofSeconds(60);
    static final Duration WINDOW = Duration.ofHours(1);
    final Instant t0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void expiresAfterTheTtl() {
        EmailVerification v = EmailVerification.first(UUID.randomUUID(), "hash", t0, TTL);
        assertThat(v.isExpired(t0.plus(TTL).minusSeconds(1))).isFalse();
        assertThat(v.isExpired(t0.plus(TTL))).isTrue();
    }

    @Test
    void locksAfterMaxWrongAttemptsAndAReissueUnlocks() {
        EmailVerification v = EmailVerification.first(UUID.randomUUID(), "hash", t0, TTL);
        assertThat(v.recordFailedAttempt(3)).isEqualTo(2);
        assertThat(v.recordFailedAttempt(3)).isEqualTo(1);
        assertThat(v.recordFailedAttempt(3)).isZero();
        assertThat(v.isLocked(3)).isTrue();
        v.reissue("hash2", t0.plusSeconds(120), TTL, WINDOW);
        assertThat(v.isLocked(3)).isFalse();
        assertThat(v.getCodeHash()).isEqualTo("hash2");
        assertThat(v.getExpiresAt()).isEqualTo(t0.plusSeconds(120).plus(TTL));
    }

    @Test
    void resendNeedsTheCooldownAndRespectsTheHourlyLimit() {
        EmailVerification v = EmailVerification.first(UUID.randomUUID(), "hash", t0, TTL);
        assertThatThrownBy(() -> v.requireCanResend(t0.plusSeconds(30), COOLDOWN, 3, WINDOW))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(MerchantErrorCode.VERIFICATION_RESEND_TOO_SOON);
        Instant t = t0;
        for (int i = 0; i < 2; i++) { // codes 2 and 3
            t = t.plusSeconds(61);
            v.requireCanResend(t, COOLDOWN, 3, WINDOW);
            v.reissue("h" + i, t, TTL, WINDOW);
        }
        Instant later = t.plusSeconds(61);
        assertThatThrownBy(() -> v.requireCanResend(later, COOLDOWN, 3, WINDOW))
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(MerchantErrorCode.VERIFICATION_SEND_LIMIT);
        // A new window starts an hour after the first code.
        Instant nextHour = t0.plus(WINDOW);
        assertThatCode(() -> v.requireCanResend(nextHour, COOLDOWN, 3, WINDOW)).doesNotThrowAnyException();
        v.reissue("h3", nextHour, TTL, WINDOW);
        assertThatCode(() -> v.requireCanResend(nextHour.plusSeconds(61), COOLDOWN, 3, WINDOW)).doesNotThrowAnyException();
    }
}
