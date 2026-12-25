package com.cityhospital.billing.outbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ClassifierAndBackoffTest {

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "201, null, SUCCESS",
            "200, null, SUCCESS",
            "409, DUPLICATE_PAYMENT, LINK_EXISTING",
            "409, REQUEST_IN_PROGRESS, RETRY",
            "409, PAYMENT_NOT_YET_REFUNDABLE, RETRY",
            "403, MERCHANT_NOT_ACTIVE, RETRY",
            "429, RATE_LIMITED, RETRY",
            "503, SERVICE_UNAVAILABLE, RETRY",
            "500, null, RETRY",
            "502, null, RETRY",
            "401, UNAUTHENTICATED, RETRY",
            "422, AMOUNT_ABOVE_LIMIT, REJECTED",
            "422, IDEMPOTENCY_KEY_REUSED, REJECTED",
            "422, REFUND_EXCEEDS_CAPTURED_AMOUNT, REJECTED",
            "400, VALIDATION_FAILED, REJECTED",
            "403, MERCHANT_SUSPENDED, REJECTED",
            "404, PAYMENT_NOT_FOUND, REJECTED"})
    void classifiesHpgAnswers(int status, String code, Classifier.Decision expected) {
        assertThat(Classifier.classify(status, code)).isEqualTo(expected);
    }

    @Test
    void backoffGrowsExponentiallyWithJitterAndACap() {
        Random random = new Random(7);
        Duration base = Duration.ofSeconds(2);
        Duration max = Duration.ofMinutes(5);
        for (int attempt = 1; attempt <= 12; attempt++) {
            long full = Math.min(base.toMillis() << (attempt - 1), max.toMillis());
            Duration d = Backoff.next(attempt, base, max, Optional.empty(), random);
            assertThat(d.toMillis()).as("attempt %d", attempt).isBetween(full / 2, full);
        }
    }

    @Test
    void retryAfterFromHpgWinsWhenLonger() {
        Duration d = Backoff.next(1, Duration.ofSeconds(2), Duration.ofMinutes(5), Optional.of(Duration.ofSeconds(30)),
                new Random(1));
        assertThat(d).isEqualTo(Duration.ofSeconds(30));
    }
}
