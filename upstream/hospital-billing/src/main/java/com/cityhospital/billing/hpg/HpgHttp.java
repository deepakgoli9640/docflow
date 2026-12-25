package com.cityhospital.billing.hpg;

import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.fault.Fault;
import com.cityhospital.billing.fault.FaultSwitches;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The only class that talks HTTP to HPG.
 * <ul>
 *   <li>OAuth2 client credentials: the access token is cached until shortly before it expires, and
 *       fetched again once if HPG answers 401.</li>
 *   <li>Timeouts: connect 2 s, answer {@code billing.read-timeout}. A timeout means "outcome unknown".</li>
 *   <li>Circuit breaker: if most recent calls fail (timeouts, network errors, 5xx), stop calling for a
 *       while instead of piling up threads and retries on a struggling HPG.</li>
 * </ul>
 */
@Component
public class HpgHttp {

    private static final Logger log = LoggerFactory.getLogger(HpgHttp.class);

    private final ConnectionStore connections;
    private final BillingProperties properties;
    private final FaultSwitches faults;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client;
    private final CircuitBreaker breaker;

    private record CachedToken(String keyId, String value, Instant refreshAt) {
    }

    private volatile CachedToken token;

    public HpgHttp(ConnectionStore connections, BillingProperties properties, FaultSwitches faults, Clock clock) {
        this.connections = connections;
        this.properties = properties;
        this.faults = faults;
        this.clock = clock;
        this.client = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1).build();
        this.breaker = CircuitBreaker.of("hpg", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(20))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build());
    }

    public CircuitBreaker.State breakerState() {
        return breaker.getState();
    }

    /** GET/POST/PUT with the bearer token. {@code extraHeaders} carries e.g. the Idempotency-Key. */
    public HpgResponse call(String method, String path, String body, Map<String, String> extraHeaders) {
        HpgConnection c = connections.get().orElseThrow(() -> new HpgCallException(HpgCallException.Kind.NOT_CONNECTED,
                "Not connected to HPG yet: enter the API key on the Settings page", null));
        HpgResponse r = send(c, method, path, body, extraHeaders, accessToken(c, false));
        if (r.status() == 401) {
            log.info("HPG answered 401; fetching a new access token and trying once more");
            r = send(c, method, path, body, extraHeaders, accessToken(c, true));
        }
        return r;
    }

    public void forgetToken() {
        token = null;
    }

    private synchronized String accessToken(HpgConnection c, boolean forceRefresh) {
        CachedToken t = token;
        if (!forceRefresh && t != null && t.keyId().equals(c.keyId()) && clock.instant().isBefore(t.refreshAt())) {
            return t.value();
        }
        String basic = Base64.getEncoder().encodeToString((c.keyId() + ":" + c.keySecret()).getBytes(StandardCharsets.UTF_8));
        HpgResponse r = send(c, "POST", "/oauth2/token", "grant_type=client_credentials",
                Map.of("Authorization", "Basic " + basic, "Content-Type", "application/x-www-form-urlencoded"), null);
        if (r.status() == 400 || r.status() == 401) {
            throw new HpgCallException(HpgCallException.Kind.NOT_CONNECTED,
                    "HPG refused the API key (" + r.status() + "): check the key id and secret on the Settings page", null);
        }
        if (!r.is2xx()) {
            throw new HpgCallException(HpgCallException.Kind.NETWORK, "Token request failed with HTTP " + r.status(), null);
        }
        JsonNode j = r.json();
        long expiresIn = j.path("expires_in").asLong(300);
        token = new CachedToken(c.keyId(), j.path("access_token").asText(),
                clock.instant().plusSeconds(Math.max(10, expiresIn - 60)));
        return token.value();
    }

    private HpgResponse send(HpgConnection c, String method, String path, String body, Map<String, String> extraHeaders,
            String bearer) {
        if (!breaker.tryAcquirePermission()) {
            throw new HpgCallException(HpgCallException.Kind.CIRCUIT_OPEN,
                    "Circuit breaker is OPEN: HPG failed repeatedly, not calling it for a while", null);
        }
        long start = System.nanoTime();
        try {
            if (faults.isOn(Fault.HPG_UNREACHABLE)) {
                throw new ConnectException("Simulated: HPG unreachable (fault switch)");
            }
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Accept", "application/json");
            headers.put("X-Correlation-Id", "his-" + UUID.randomUUID().toString().substring(0, 13));
            if (body != null) {
                headers.put("Content-Type", "application/json");
            }
            if (bearer != null) {
                headers.put("Authorization", "Bearer " + bearer);
            }
            headers.putAll(extraHeaders);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(c.baseUrl() + path)).timeout(properties.readTimeout());
            headers.forEach(b::header);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long nanos = System.nanoTime() - start;
            if (res.statusCode() >= 500) {
                breaker.onError(nanos, TimeUnit.NANOSECONDS, new IOException("HTTP " + res.statusCode()));
            } else {
                breaker.onSuccess(nanos, TimeUnit.NANOSECONDS);
            }
            return new HpgResponse(res.statusCode(), res.headers().map(), res.body(), Duration.ofNanos(nanos));
        } catch (HttpTimeoutException e) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            throw new HpgCallException(HpgCallException.Kind.TIMEOUT,
                    "No answer from HPG within " + properties.readTimeout().toSeconds() + " s: outcome unknown", e);
        } catch (IOException e) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            throw new HpgCallException(HpgCallException.Kind.NETWORK, "Cannot reach HPG at " + c.baseUrl() + ": "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            breaker.releasePermission();
            throw new HpgCallException(HpgCallException.Kind.NETWORK, "Interrupted", e);
        }
    }

    public ObjectMapper json() {
        return json;
    }
}
