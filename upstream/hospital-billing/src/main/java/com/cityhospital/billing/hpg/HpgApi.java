package com.cityhospital.billing.hpg;

import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** HPG's public API, as documented for hospitals. Nothing here depends on HPG's code. */
@Component
public class HpgApi {

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private final HpgHttp http;

    public HpgApi(HpgHttp http) {
        this.http = http;
    }

    public HpgResponse createPayment(String idempotencyKey, String body) {
        return http.call("POST", "/api/v1/payments", body, Map.of(IDEMPOTENCY_KEY, idempotencyKey));
    }

    public HpgResponse createRefund(String idempotencyKey, String body) {
        return http.call("POST", "/api/v1/refunds", body, Map.of(IDEMPOTENCY_KEY, idempotencyKey));
    }

    public HpgResponse getPayment(UUID paymentId) {
        return http.call("GET", "/api/v1/payments/" + paymentId, null, Map.of());
    }

    public HpgResponse getRefund(UUID refundId) {
        return http.call("GET", "/api/v1/refunds/" + refundId, null, Map.of());
    }

    public HpgResponse listPayments(Instant from, Instant to, int page, int size) {
        return http.call("GET", "/api/v1/payments?from=" + enc(from.toString()) + "&to=" + enc(to.toString())
                + "&page=" + page + "&size=" + size + "&sort=createdAt,asc", null, Map.of());
    }

    public HpgResponse me() {
        return http.call("GET", "/api/v1/merchants/me", null, Map.of());
    }

    public HpgResponse configuration() {
        return http.call("GET", "/api/v1/merchants/me/configuration", null, Map.of());
    }

    public HpgResponse replaceConfiguration(String body) {
        return http.call("PUT", "/api/v1/merchants/me/configuration", body, Map.of());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
