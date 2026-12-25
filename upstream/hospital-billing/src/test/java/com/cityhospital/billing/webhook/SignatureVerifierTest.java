package com.cityhospital.billing.webhook;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class SignatureVerifierTest {

    private static final String SECRET = "whsec_test";
    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final Duration FIVE_MIN = Duration.ofMinutes(5);
    private static final String BODY = "{\"eventId\":\"e1\",\"type\":\"payment.captured\"}";

    private static String sign(long ts, String body) {
        return "v1=" + SignatureVerifier.hmacHex(SECRET, ts + "." + body);
    }

    @Test
    void acceptsAFreshCorrectSignature() {
        long ts = NOW.getEpochSecond();
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(ts), sign(ts, BODY), BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.OK);
    }

    @Test
    void rejectsAChangedBody() {
        long ts = NOW.getEpochSecond();
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(ts), sign(ts, BODY), BODY.replace("captured", "failed"),
                NOW, FIVE_MIN)).isEqualTo(SignatureVerifier.Result.BAD_SIGNATURE);
    }

    @Test
    void rejectsTheWrongSecret() {
        long ts = NOW.getEpochSecond();
        String other = "v1=" + SignatureVerifier.hmacHex("someone-else", ts + "." + BODY);
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(ts), other, BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.BAD_SIGNATURE);
    }

    @Test
    void rejectsAnOldDeliveryEvenWithAValidSignature() {
        long old = NOW.minus(Duration.ofMinutes(6)).getEpochSecond();
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(old), sign(old, BODY), BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.TOO_OLD);
    }

    @Test
    void rejectsATimestampMovedForwardBecauseItIsSigned() {
        long old = NOW.minus(Duration.ofMinutes(6)).getEpochSecond();
        long now = NOW.getEpochSecond();
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(now), sign(old, BODY), BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.BAD_SIGNATURE);
    }

    @Test
    void acceptsOneOfSeveralSignaturesDuringSecretRotation() {
        long ts = NOW.getEpochSecond();
        String header = "v1=" + SignatureVerifier.hmacHex("old-secret", ts + "." + BODY) + ", " + sign(ts, BODY);
        assertThat(SignatureVerifier.verify(SECRET, String.valueOf(ts), header, BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.OK);
    }

    @Test
    void missingOrGarbledHeaders() {
        assertThat(SignatureVerifier.verify(SECRET, null, "v1=x", BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.MISSING_HEADERS);
        assertThat(SignatureVerifier.verify(SECRET, "yesterday", "v1=x", BODY, NOW, FIVE_MIN))
                .isEqualTo(SignatureVerifier.Result.BAD_TIMESTAMP);
    }
}
