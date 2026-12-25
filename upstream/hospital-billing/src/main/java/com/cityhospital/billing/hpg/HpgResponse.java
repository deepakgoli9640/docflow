package com.cityhospital.billing.hpg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** One HTTP answer from HPG. Error bodies are RFC 9457 problem details with an errorCode. */
public record HpgResponse(int status, Map<String, List<String>> headers, String body, Duration took) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public boolean is2xx() {
        return status >= 200 && status < 300;
    }

    public JsonNode json() {
        if (body == null || body.isBlank()) {
            return MissingNode.getInstance();
        }
        try {
            return JSON.readTree(body);
        } catch (Exception e) {
            return MissingNode.getInstance();
        }
    }

    public String errorCode() {
        return json().path("errorCode").asText(null);
    }

    public String detail() {
        JsonNode j = json();
        String d = j.path("detail").asText(null);
        return d != null ? d : j.path("title").asText(body == null ? "" : body.substring(0, Math.min(200, body.length())));
    }

    public Optional<String> header(String name) {
        return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                .flatMap(e -> e.getValue().stream()).findFirst();
    }

    /** HPG marks an answer to a repeated Idempotency-Key with this header. */
    public boolean replayed() {
        return header("Idempotent-Replayed").map("true"::equalsIgnoreCase).orElse(false);
    }

    public Optional<Duration> retryAfter() {
        return header("Retry-After").flatMap(v -> {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(v.trim())));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        });
    }
}
