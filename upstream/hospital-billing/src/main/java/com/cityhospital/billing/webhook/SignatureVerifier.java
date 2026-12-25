package com.cityhospital.billing.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Checks HPG's webhook signature: X-HPG-Signature = "v1=" + hex(HMAC-SHA256(secret, timestamp + "." + body)).
 * <ul>
 *   <li>The HMAC proves the call came from HPG (only HPG and we know the secret) and that the body was not changed.</li>
 *   <li>The timestamp is part of what is signed, and must be recent: a captured request cannot be replayed later.</li>
 *   <li>Comparison is constant-time (MessageDigest.isEqual), so timing reveals nothing about the right signature.</li>
 * </ul>
 */
public final class SignatureVerifier {

    public enum Result { OK, MISSING_HEADERS, BAD_TIMESTAMP, TOO_OLD, BAD_SIGNATURE }

    private SignatureVerifier() {
    }

    public static Result verify(String secret, String timestampHeader, String signatureHeader, String body,
            Instant now, Duration tolerance) {
        if (timestampHeader == null || signatureHeader == null) {
            return Result.MISSING_HEADERS;
        }
        long ts;
        try {
            ts = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            return Result.BAD_TIMESTAMP;
        }
        if (Math.abs(now.getEpochSecond() - ts) > tolerance.toSeconds()) {
            return Result.TOO_OLD;
        }
        byte[] expected = ("v1=" + hmacHex(secret, ts + "." + body)).getBytes(StandardCharsets.US_ASCII);
        for (String candidate : signatureHeader.split(",")) { // several v1= values while a secret is being rotated
            if (MessageDigest.isEqual(expected, candidate.trim().getBytes(StandardCharsets.US_ASCII))) {
                return Result.OK;
            }
        }
        return Result.BAD_SIGNATURE;
    }

    public static String hmacHex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
